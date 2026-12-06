package dev.agaminggod.mineagen.server.perception;

import com.google.gson.*;
import java.util.*;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.storage.LevelResource;

/**
 * Memories belong to the player's UUID across bodies and dimensions. They are saved with the world, one file per player
 * in the world's data folder, so a server restart keeps the walked way home; a save point can seed the same file.
 */
public final class RouteMemory {
 private static final org.slf4j.Logger LOGGER = org.slf4j.LoggerFactory.getLogger(RouteMemory.class);
 private static final Map<UUID, RouteMemory> PLAYERS = new HashMap<>();
 private static MinecraftServer server;
 static final int FILE_FORMAT = 1;
 /** Saved footsteps: the newest this many. The longest game measured walked 17,539 in 355 minutes. */
 static final int MAX_SAVED_FOOTSTEPS = 32_768;
 /** Saved remembered resource blocks per dimension, newest first kept. */
 static final int MAX_SAVED_RESOURCES = 1_024;
 /** A file larger than this is not read: a full route is about 1.5 MB. */
 static final long MAX_FILE_BYTES = 8L << 20;
 private int changes;
 private String savedStamp;
 private final WalkedRoute route = new WalkedRoute();
 private final Map<String, LinkedHashMap<String, JsonObject>> resources = new HashMap<>();
 private WalkedRoute.Point death;
 private ServerPlayer body;
 private boolean wasAlive;
 private WalkedRoute.Point lastPortal;
 private WalkedRoute.Point lastPosition;
 /** Footsteps the body stood on under open sky, oldest first: the ways out a retrace can walk back up to. */
 private final LinkedHashSet<WalkedRoute.Point> sky = new LinkedHashSet<>();
 static final int SKY_FOOTSTEPS = 4096;
 private Object wayUpKey;
 private JsonObject wayUp;
 private long wayUpAt;
 private int skyVersion;
 /** wayUp searches at most this often per bot: on a long game's route (18,000 footsteps) one search took 3.7 ms, 6.2 ms when nothing connects. */
 static final long WAY_UP_EVERY_NANOS=1_000_000_000L;
 private RouteMemory() {}
 static RouteMemory blank() { return new RouteMemory(); }
 public static RouteMemory of(ServerPlayer p) { return memory(p.getUUID()); }
 private static RouteMemory memory(UUID id) { return PLAYERS.computeIfAbsent(id, RouteMemory::load); }
 public static void died(UUID id, dev.agaminggod.mineagen.agent.AgentDeathSnapshot snapshot) {
  RouteMemory m=memory(id);
  m.death=new WalkedRoute.Point(snapshot.dimensionId(),(int)Math.floor(snapshot.x()),(int)Math.floor(snapshot.y()),(int)Math.floor(snapshot.z()));
  m.route.disconnect();m.wasAlive=false;m.lastPosition=null;m.lastPortal=null;m.changes++;
 }
 public static void register() {
  net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents.SERVER_STARTING.register(starting -> { PLAYERS.clear(); server=starting; });
  net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents.END_SERVER_TICK.register(ticking -> {
   for (ServerPlayer p:ticking.getPlayerList().getPlayers()) of(p).observe(p);
  });
  // With every world save (autosave, /save-all, shutdown): a crash loses at most the footsteps since the last one.
  net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents.AFTER_SAVE.register((saved, flush, force) -> saveAll(saved));
  net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents.SERVER_STOPPING.register(stopping -> { saveAll(stopping); PLAYERS.clear(); server=null; });
 }
 /**
  * Save-point setup only: footsteps the player walked in order in one dimension, linked as if walked now, and the
  * portal it came through. A save point regenerates its world from the seed, so this is how it carries the walked way
  * home; returns the remembered footstep count.
  */
 public static int remember(UUID id, String dimension, List<int[]> footsteps) {
  RouteMemory m=memory(id);
  List<WalkedRoute.Point> walk=new ArrayList<>(footsteps.size());
  for(int[] at:footsteps) walk.add(new WalkedRoute.Point(dimension,at[0],at[1],at[2]));
  m.route.appendWalk(walk);m.changes++;
  return m.route.size();
 }
 public static void rememberPortal(UUID id, String dimension, int x, int y, int z) {
  RouteMemory m=memory(id);
  m.lastPortal=new WalkedRoute.Point(dimension,x,y,z);m.changes++;
 }
 /** The folder holding one route file per player UUID, also where a save point puts the route it carries. */
 public static Path folder(MinecraftServer s) { return s.getWorldPath(LevelResource.ROOT).resolve("data").resolve("mineagen-route-memory"); }
 private static RouteMemory load(UUID id) {
  RouteMemory m=new RouteMemory();
  if(server==null) return m;
  Path file=folder(server).resolve(id+".json");
  try {
   if(!Files.isRegularFile(file)) return m;
   if(Files.size(file)>MAX_FILE_BYTES) { LOGGER.warn("Route memory {} is over {} bytes; starting without it", file.getFileName(), MAX_FILE_BYTES); return m; }
   m.read(JsonParser.parseString(Files.readString(file)).getAsJsonObject());
   m.savedStamp=m.stamp();
  } catch (IOException | RuntimeException exception) {
   LOGGER.warn("Could not read route memory {}; starting without it", file.getFileName(), exception);
   return new RouteMemory();
  }
  return m;
 }
 private static void saveAll(MinecraftServer s) {
  for(Map.Entry<UUID,RouteMemory> e:PLAYERS.entrySet()) {
   RouteMemory m=e.getValue();
   String stamp=m.stamp();
   if(stamp.equals(m.savedStamp)) continue;
   Path dir=folder(s), file=dir.resolve(e.getKey()+".json"), staged=dir.resolve(e.getKey()+".json.tmp");
   try {
    Files.createDirectories(dir);
    Files.writeString(staged,m.write().toString());
    try { Files.move(staged,file,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING); }
    catch (AtomicMoveNotSupportedException ignored) { Files.move(staged,file,StandardCopyOption.REPLACE_EXISTING); }
    m.savedStamp=stamp;
   } catch (IOException | RuntimeException exception) {
    LOGGER.warn("Could not save route memory {}", file.getFileName(), exception);
   }
  }
 }
 private String stamp() { return route.version()+"/"+skyVersion+"/"+changes; }
 JsonObject write() {
  List<String> dims=new ArrayList<>();
  JsonObject out=route.write(MAX_SAVED_FOOTSTEPS,dims);
  out.addProperty("format",FILE_FORMAT);
  JsonArray open=new JsonArray(); for(WalkedRoute.Point p:sky) WalkedRoute.writePoint(open,p,dims); out.add("sky",open);
  if(lastPortal!=null) { JsonArray a=new JsonArray(); WalkedRoute.writePoint(a,lastPortal,dims); out.add("portal",a); }
  if(death!=null) { JsonArray a=new JsonArray(); WalkedRoute.writePoint(a,death,dims); out.add("death",a); }
  JsonArray kept=new JsonArray();
  for(LinkedHashMap<String,JsonObject> seen:resources.values()) { List<JsonObject> rows=new ArrayList<>(seen.values()); rows.subList(Math.max(0,rows.size()-MAX_SAVED_RESOURCES),rows.size()).forEach(kept::add); }
  out.add("resources",kept);
  JsonArray names=new JsonArray(); dims.forEach(names::add); out.add("dimensions",names);
  return out;
 }
 void read(JsonObject in) {
  if(!in.has("format") || in.get("format").getAsInt()!=FILE_FORMAT) throw new IllegalArgumentException("unknown route memory format");
  List<String> dims=new ArrayList<>(); for(JsonElement d:in.getAsJsonArray("dimensions")) dims.add(d.getAsString());
  route.read(in,dims);
  if(in.has("sky")) { List<WalkedRoute.Point> open=WalkedRoute.readPoints(in.getAsJsonArray("sky"),dims); open.subList(Math.max(0,open.size()-SKY_FOOTSTEPS),open.size()).forEach(sky::add); }
  if(in.has("portal")) lastPortal=WalkedRoute.readPoints(in.getAsJsonArray("portal"),dims).getFirst();
  if(in.has("death")) death=WalkedRoute.readPoints(in.getAsJsonArray("death"),dims).getFirst();
  if(in.has("resources")) for(JsonElement e:in.getAsJsonArray("resources")) {
   JsonObject r=e.getAsJsonObject();
   resources.computeIfAbsent(r.get("dimension").getAsString(),k->new LinkedHashMap<>()).put(r.get("x")+","+r.get("y")+","+r.get("z"),r);
  }
  skyVersion++;
 }
 public static WalkedRoute.Point point(ServerPlayer p) {
  BlockPos b=p.blockPosition();int y=(int)Math.floor(p.getY()+0.5D);
  // At a bridge or portal lip the centre can hang over air while the body still stands on the neighbouring rim.
  // Match travel's footing anchor, so history never turns that overhanging centre into a standing waypoint.
  BlockPos under=new BlockPos(b.getX(),y-1,b.getZ());
  if(p.onGround() && p.level().getBlockState(under).getCollisionShape(p.level(),under).isEmpty()) {
   BlockPos support=p.getOnPos();
   if(!p.level().getBlockState(support).getCollisionShape(p.level(),support).isEmpty()) b=support;
  }
  return new WalkedRoute.Point(p.level().dimension().identifier().toString(),b.getX(),y,b.getZ());
 }
 private void observe(ServerPlayer p) {
  if (!p.isAlive()) {
   if(wasAlive) death=point(p);
   route.disconnect(); wasAlive=false; body=p; return;
  }
  if (body!=null && body!=p && !body.isAlive()) route.disconnect();
  body=p; wasAlive=true;
  // Contact is player knowledge, including an End portal just below the feet.
  boolean portal=false;
  for (int y=-1;y<=1;y++) {
   String id=BuiltInRegistries.BLOCK.getKey(p.level().getBlockState(p.blockPosition().offset(0,y,0)).getBlock()).toString();
   if(id.equals("minecraft:nether_portal")||id.equals("minecraft:end_portal")||id.equals("minecraft:end_gateway")) portal=true;
  }
  WalkedRoute.Point at=point(p);
  if(lastPosition!=null && !lastPosition.dimension().equals(at.dimension()) && lastPortal!=null && lastPosition.distance(lastPortal)<=5) route.step(lastPortal,true);
  if (p.onGround() || p.isInWater() || p.onClimbable() || lastPosition!=null && !lastPosition.dimension().equals(at.dimension())) {
   route.step(at,portal);
   if(p.onGround() && !at.equals(lastPosition) && ServerObservationCollector.skyOpenAt(p.level(),new BlockPos(at.x(),at.y()+1,at.z()))) {
    // A footstep new to the set changes which sky spots exist (and, once full, evicts the oldest): the way up is stale.
    if(!sky.remove(at)) skyVersion++;
    sky.add(at);
    if(sky.size()>SKY_FOOTSTEPS) sky.remove(sky.iterator().next());
   }
  }
  if(p.onClimbable() && !route.climbable(at)) { route.mark(at,WalkedRoute.CLIMBABLE); changes++; }
  lastPosition=at;
 }
 /** The nearest portal this body touched or saw in its current dimension since its last death; null when none. */
 public WalkedRoute.Point portal(ServerPlayer p) {
  return lastPortal!=null && lastPortal.dimension().equals(point(p).dimension()) ? lastPortal : null;
 }
 public WalkedRoute.Path path(ServerPlayer p, String dimension, double x,double y,double z) {
  return path(p,dimension,x,y,z,Set.of());
 }
 /** The walked way, leaving out remembered footsteps a leg of this retrace already failed to reach. */
 public WalkedRoute.Path path(ServerPlayer p, String dimension, double x,double y,double z,Set<WalkedRoute.Point> avoid) {
  return route.path(point(p),new WalkedRoute.Point(dimension,(int)Math.floor(x),(int)Math.floor(y),(int)Math.floor(z)),avoid);
 }
 /** Remembered footsteps around a waypoint (see WalkedRoute.around). */
 public Set<WalkedRoute.Point> around(WalkedRoute.Point at,double radius) { return route.around(at,radius); }
 /** Whether a footstep was remembered in this cell: the block under it held the body then. */
 public boolean stood(WalkedRoute.Point at) { return route.contains(at); }
 /** Remembered footsteps straight overhead that cut the walked way to the target short (see WalkedRoute.columnShortcuts). */
 public java.util.List<WalkedRoute.Point> columnShortcuts(ServerPlayer p,String dimension,double x,double y,double z,int maxRise,double margin,java.util.Set<WalkedRoute.Point> skip) {
  return route.columnShortcuts(point(p),new WalkedRoute.Point(dimension,(int)Math.floor(x),(int)Math.floor(y),(int)Math.floor(z)),maxRise,margin,skip);
 }
 public boolean climbable(WalkedRoute.Point at) { return route.climbable(at); }
 public void mark(ServerPlayer p,String hazard) {route.mark(point(p),hazard);changes++;}
 /** Notes a resource as the newest seen, so the save cap drops by when it was last seen; true when it changed. */
 static boolean note(LinkedHashMap<String,JsonObject> seen,String key,JsonObject r) { JsonObject old=seen.remove(key); seen.put(key,r); return !r.equals(old); }
 public void seen(ServerPlayer p, JsonArray blocks) {
  String dim=point(p).dimension();
  LinkedHashMap<String,JsonObject> seen=resources.computeIfAbsent(dim,k->new LinkedHashMap<>());
  for(JsonElement e:blocks) {
   JsonObject b=e.getAsJsonObject(); String id=b.get("blockId").getAsString();
   if(id.equals("minecraft:lava") && route.mark(point(p),"seen lava nearby")) changes++;
   String kind=id.endsWith("_log")||id.endsWith("_stem")||id.endsWith("_wood")||id.endsWith("_hyphae")?"wood":id.endsWith("_planks")?"planks":id.equals("minecraft:crafting_table")?"crafting table":id.endsWith(":chest")||id.endsWith(":barrel")?"chest":null;
   if(id.equals("minecraft:nether_portal")||id.equals("minecraft:end_portal")||id.equals("minecraft:end_gateway")) {
    WalkedRoute.Point portalPoint=new WalkedRoute.Point(dim,b.get("x").getAsInt(),b.get("y").getAsInt(),b.get("z").getAsInt());
    if(lastPortal==null || !lastPortal.dimension().equals(dim) || point(p).distance(portalPoint)<point(p).distance(lastPortal)) { if(!portalPoint.equals(lastPortal)) changes++; lastPortal=portalPoint; }
   }
   String key=b.get("x")+","+b.get("y")+","+b.get("z");
   if(kind==null) {if(seen.remove(key)!=null) changes++;continue;}
   JsonObject r=new JsonObject();for(String field:List.of("blockId","x","y","z")) r.add(field,b.get(field).deepCopy());r.addProperty("kind",kind);r.addProperty("dimension",dim);if(note(seen,key,r)) changes++;
  }
 }
 /**
  * The open-sky footstep the walked route reaches from here by the shortest walk, with connected false when none does.
  * The status line offers a retrace up only on this fact: a remembered sky spot the route cannot reach (one from before a
  * death, above a fall) made retrace refuse with NO_ROUTE again and again. Null where the status line never shows it
  * (outside the Overworld, under open sky); otherwise searched again when the body or the route changed, at most once
  * a second, since every new footstep changes the route.
  */
 private JsonObject wayUp(ServerPlayer p) {
  WalkedRoute.Point from=point(p);
  if(!from.dimension().equals("minecraft:overworld") || ServerObservationCollector.skyOpenAt(p.level(),BlockPos.containing(p.getEyePosition()))) return null;
  Object key=java.util.List.of(from,route.version(),skyVersion);
  long now=System.nanoTime();
  if(wayUp!=null && (key.equals(wayUpKey) || now-wayUpAt<WAY_UP_EVERY_NANOS)) return wayUp;
  JsonObject out=new JsonObject();
  WalkedRoute.Path path=route.nearestOf(from,sky);
  out.addProperty("connected",path!=null);
  if(path!=null) {
   WalkedRoute.Point at=path.points().getLast();
   out.addProperty("dimension",at.dimension());out.addProperty("x",at.x());out.addProperty("y",at.y());out.addProperty("z",at.z());
   out.addProperty("length",Math.round(path.length()));out.addProperty("waypoints",path.points().size());
   if(path.join()>0) out.addProperty("join",Math.round(path.join()));
  }
  wayUpKey=key;wayUp=out;wayUpAt=now;
  return out;
 }
 public JsonObject facts(ServerPlayer p) {
  JsonObject out=new JsonObject();out.addProperty("walkedCells",route.size());
  if(death!=null) {
   JsonObject target=new JsonObject();target.addProperty("dimension",death.dimension());target.addProperty("x",death.x());target.addProperty("y",death.y());target.addProperty("z",death.z());out.add("death",target);
   WalkedRoute.Path path=path(p,death.dimension(),death.x(),death.y(),death.z());
   out.addProperty("connected",path!=null);
   if(path!=null) {
    out.addProperty("length",Math.round(path.length()));out.addProperty("waypoints",path.points().size());
    JsonArray hazards=new JsonArray();path.hazards().stream().sorted().forEach(hazards::add);out.add("hazards",hazards);
    JsonArray portals=new JsonArray();
    for(int i=1;i<path.points().size();i++) if(!path.points().get(i-1).dimension().equals(path.points().get(i).dimension())) {
     WalkedRoute.Point a=path.points().get(i-1);JsonObject v=new JsonObject();v.addProperty("dimension",a.dimension());v.addProperty("x",a.x());v.addProperty("y",a.y());v.addProperty("z",a.z());v.addProperty("to",path.points().get(i).dimension());portals.add(v);
    }
    out.add("portals",portals);
   }
  }
  JsonObject way=wayUp(p);
  if(way!=null) out.add("wayUp",way);
  WalkedRoute.Point home=portal(p);
  if(home!=null) { JsonObject v=new JsonObject();v.addProperty("dimension",home.dimension());v.addProperty("x",home.x());v.addProperty("y",home.y());v.addProperty("z",home.z());out.add("portal",v); }
  JsonArray nearest=new JsonArray();
  for(String kind:List.of("wood","planks","crafting table","chest")) resources.getOrDefault(point(p).dimension(),new LinkedHashMap<>()).values().stream()
    .filter(r->r.get("kind").getAsString().equals(kind)).min(Comparator.comparingDouble(r->Math.pow(r.get("x").getAsDouble()-p.getX(),2)+Math.pow(r.get("y").getAsDouble()-p.getY(),2)+Math.pow(r.get("z").getAsDouble()-p.getZ(),2))).ifPresent(nearest::add);
  out.add("seenResources",nearest);return out;
 }
}
