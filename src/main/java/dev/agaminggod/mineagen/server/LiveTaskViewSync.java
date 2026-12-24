package dev.agaminggod.mineagen.server;

import com.google.gson.JsonObject;
import dev.agaminggod.mineagen.agent.AgentId;
import dev.agaminggod.mineagen.control.AgentControlSnapshot;
import dev.agaminggod.mineagen.control.LiveTaskViewData;
import dev.agaminggod.mineagen.control.LiveTaskViewPayload;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.WeakHashMap;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;

/** Operator-only, on-demand views. No subscription creates provider work. */
public final class LiveTaskViewSync {
 private static final Map<MinecraftServer, State> STATES=WorldMemory.perWorld(new WeakHashMap<>());
 private static final class State {
  final Map<UUID,CachedView> cached=new HashMap<>();
  final Map<UUID,Set<UUID>> waiting=new HashMap<>();
  final Map<UUID,Integer> requested=new HashMap<>();
  final Map<UUID,SentView> sent=new HashMap<>();
 }
 /** The last view a player was sent, and the server tick it left. */
 record SentView(LiveTaskViewPayload.Snapshot view,int tick) {
  /** An open window asks twice a second and already shows this view; one is still repeated now and then in case it lost it. */
  static boolean stillShown(SentView last,LiveTaskViewPayload.Snapshot next,int tick) {
   return last!=null && tick>=last.tick() && tick-last.tick()<REPEAT_TICKS && last.view().equals(next);
  }
 }
 static final int REPEAT_TICKS=40;
 // Serialize once per accepted response, shared by all immediate replay recipients.
 private record CachedView(long goalRevision,String json) { }
 private LiveTaskViewSync() { }
 public static void request(ServerPlayer player,UUID id) {
  var server=player.level().getServer();
  if(!GoalControl.mayControl(player.createCommandSourceStack())) { send(player,id,false,"Operator permission is required","{}"); return; }
  var record=AgentManager.get(server).records().stream().filter(r->r.agentId().toString().equals(id.toString())).findFirst();
  if(record.isEmpty()) { send(player,id,false,"Agent is no longer available","{}"); return; }
  var state=STATES.computeIfAbsent(server,s->new State());
  boolean online=AgentServerRuntime.automationAvailable(server);
  CachedView cached=state.cached.get(id);
  if(cached!=null && cached.goalRevision()!=record.get().goalRevision()) { state.cached.remove(id); cached=null; }
  var replay=new LiveTaskViewPayload.Snapshot(id,online,online?(cached==null?"Waiting for live task data":"Connected"):offlineStatus(AgentServerRuntime.automationStatus(server),cached!=null),cached==null?"{}":cached.json());
  if(!SentView.stillShown(state.sent.get(player.getUUID()),replay,server.getTickCount())) send(player,replay);
  if(!online) { state.waiting.remove(id); return; }
  state.waiting.computeIfAbsent(id,k->new HashSet<>()).add(player.getUUID());
  if(server.getTickCount()-state.requested.getOrDefault(id,-100)>=10) {
   state.requested.put(id,server.getTickCount()); AgentServerRuntime.requestTaskView(server,AgentId.parse(id.toString()));
  }
 }
 /** "Starting" in the control center's sense while nothing has failed; warns about old data only when some is shown. */
 static String offlineStatus(String automationStatus,boolean showsData) {
  String state=AgentControlSnapshot.STATUS_CONNECTING.equals(automationStatus)?"Starting":"Coordinator offline";
  return showsData?state+"; displayed data may be stale":state;
 }
 public static void accept(MinecraftServer server,AgentId id,JsonObject payload) {
  JsonObject checked; String encoded;
  try { encoded=payload.toString(); checked=LiveTaskViewData.parse(encoded); } catch(RuntimeException invalid) { return; }
  if(checked.size()==0) return;
  var record=AgentManager.get(server).records().stream().filter(r->r.agentId().equals(id)).findFirst();
  if(record.isEmpty() || checked.get("goalRevision").getAsLong()!=record.get().goalRevision()) return;
  var state=STATES.computeIfAbsent(server,s->new State()); UUID uuid=UUID.fromString(id.toString());
  state.cached.put(uuid,new CachedView(checked.get("goalRevision").getAsLong(),encoded));
  for(UUID playerId:state.waiting.getOrDefault(uuid,Set.of())) {
   var player=server.getPlayerList().getPlayer(playerId);
   if(player!=null && GoalControl.mayControl(player.createCommandSourceStack())) send(player,uuid,true,"Connected",encoded);
  }
  state.waiting.remove(uuid);
  Set<UUID> present=new HashSet<>(); for(var agent:AgentManager.get(server).records()) present.add(UUID.fromString(agent.agentId().toString()));
  state.cached.keySet().retainAll(present); state.requested.keySet().retainAll(present); state.waiting.keySet().retainAll(present);
  state.sent.keySet().removeIf(playerId->server.getPlayerList().getPlayer(playerId)==null);
 }
 private static void send(ServerPlayer player,UUID id,boolean online,String status,String json) {
  send(player,new LiveTaskViewPayload.Snapshot(id,online,status,json));
 }
 private static void send(ServerPlayer player,LiveTaskViewPayload.Snapshot view) {
  if(!ServerPlayNetworking.canSend(player,LiveTaskViewPayload.Snapshot.TYPE)) return;
  ServerPlayNetworking.send(player,view);
  var server=player.level().getServer();
  STATES.computeIfAbsent(server,s->new State()).sent.put(player.getUUID(),new SentView(view,server.getTickCount()));
 }
}
