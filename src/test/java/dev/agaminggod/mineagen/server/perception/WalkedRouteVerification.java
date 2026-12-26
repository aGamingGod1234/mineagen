package dev.agaminggod.mineagen.server.perception;

import java.lang.reflect.Field;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.storage.LevelStorageSource;

public final class WalkedRouteVerification {
 public static int verify() {
  WalkedRoute r=new WalkedRoute();
  for(int x=0;x<=12;x++) r.step(p("ow",x,64,0),false);
  for(int z=1;z<=12;z++) r.step(p("ow",12,64,z),false);
  r.mark(p("ow",12,64,6),"seen lava nearby");
  r.disconnect();
  WalkedRoute.Path path=r.path(p("ow",0,64,0),p("ow",12,64,12));
  check(path!=null && path.length()==24,"death retains the long route");
  check(path.points().contains(p("ow",12,64,0)),"compaction keeps the corner instead of cutting a wall");
  check(path.hazards().contains("seen lava nearby"),"route hazards survive compaction");
  check(path.points().size()<25,"straight footsteps compact into waypoints");
  r.step(p("ow",100,64,100),false);
  check(r.path(p("ow",100,64,100),p("ow",12,64,12))==null,"respawn never creates a teleport edge");
  WalkedRoute n=new WalkedRoute();
  n.step(p("ow",0,64,0),false);n.step(p("ow",1,64,0),true);
  n.step(p("nether",10,64,0),false);n.step(p("nether",11,64,0),false);n.disconnect();
  check(n.path(p("ow",0,64,0),p("nether",11,64,0)).length()==2,"portal crossing preserves both walked legs");
  check(n.path(p("nether",11,64,0),p("ow",0,64,0))!=null,"Nether return portal is usable both ways");
  WalkedRoute e=new WalkedRoute();e.step(p("ow",0,64,0),true);e.step(p("minecraft:the_end",100,49,0),false);
  check(e.path(p("minecraft:the_end",100,49,0),p("ow",0,64,0))==null,"End arrival is not a return portal");
  WalkedRoute t=new WalkedRoute();t.step(p("ow",0,64,0),false);t.step(p("nether",0,64,0),false);
  check(t.path(p("ow",0,64,0),p("nether",0,64,0))==null,"a dimension teleport without portal contact is disconnected");
  WalkedRoute ladder=new WalkedRoute();
  for(int y=64;y<=68;y++) ladder.step(p("ow",0,y,0),false);
  check(ladder.path(p("ow",1,64,0),p("ow",0,68,0)).points().getFirst().y()==64,"a nearby vertical route joins at the reachable floor, not an elevated rung");
  WalkedRoute shaft=new WalkedRoute();shaft.step(p("ow",0,64,0),false);shaft.step(p("ow",0,63,0),false);shaft.step(p("ow",0,62,0),false);
  check(shaft.path(p("ow",0,62,0),p("ow",0,64,0)).hazards().stream().anyMatch(h->h.startsWith("shaft:")),"unit shaft steps retain the tools and blocks needed in reverse");
  n.step(p("ow",1,64,0),true);n.step(p("nether",10,64,1),false);
  check(n.path(p("nether",10,64,1),p("nether",11,64,0)).points().stream().allMatch(point->point.dimension().equals("nether")),"a shifted portal exit joins the nearby walked route instead of crossing twice");
  // A lower tunnel walked back under the upper one: the upper footstep straight overhead is the climb that saves the loop.
  WalkedRoute loop=new WalkedRoute();
  for(int z=0;z<=10;z++) loop.step(p("ow",0,70,z),false);
  for(int i=1;i<=6;i++) loop.step(p("ow",0,70-i,10+i),false);
  for(int z=15;z>=2;z--) loop.step(p("ow",0,64,z),false);
  java.util.List<WalkedRoute.Point> up=loop.columnShortcuts(p("ow",0,64,2),p("ow",0,70,0),12,4,java.util.Set.of());
  check(up.equals(java.util.List.of(p("ow",0,70,2))),"the upper tunnel overhead cuts the walked loop short");
  check(loop.columnShortcuts(p("ow",0,64,2),p("ow",0,70,0),12,4,java.util.Set.of(p("ow",0,70,2))).isEmpty(),"a refused column is not offered again");
  check(loop.columnShortcuts(p("ow",0,64,2),p("ow",0,70,0),5,4,java.util.Set.of()).isEmpty(),"a footstep higher than the climb limit is left out");
  // A shaft walked straight up saves nothing beyond its own climb, so the plain route stands.
  WalkedRoute straight=new WalkedRoute();
  for(int y=64;y<=70;y++) straight.step(p("ow",5,y,0),false);
  for(int x=6;x<=10;x++) straight.step(p("ow",x,70,0),false);
  check(straight.columnShortcuts(p("ow",5,64,0),p("ow",10,70,0),12,4,java.util.Set.of()).isEmpty(),"the walked shaft itself is no shortcut");
  // A stair dug down (step forward, then drop in place) is walked back up as diagonal steps, not a pillar per step.
  WalkedRoute stair=new WalkedRoute();
  for(int i=0;i<=6;i++) {stair.step(p("ow",0,70-i,i),false);stair.step(p("ow",0,70-i,i+1),false);}
  stair.step(p("ow",0,63,7),false);
  WalkedRoute.Path climb=stair.path(p("ow",0,63,7),p("ow",0,70,0));
  boolean straightUp=false;
  for(int i=1;i<climb.points().size();i++) {WalkedRoute.Point a=climb.points().get(i-1),b=climb.points().get(i);straightUp|=a.x()==b.x() && a.z()==b.z();}
  check(!straightUp,"no stair step is climbed straight up");
  check(climb.points().size()<=5,"the stair compacts into a few diagonal legs");
  WalkedRoute rungs=new WalkedRoute();
  for(int y=64;y<=68;y++) {rungs.step(p("ow",0,y,0),false);rungs.mark(p("ow",0,y,0),WalkedRoute.CLIMBABLE);}
  rungs.step(p("ow",1,68,0),false);
  check(rungs.path(p("ow",0,64,0),p("ow",1,68,0)).points().contains(p("ow",0,68,0)),"a ladder's top rung stays a waypoint");
  // A respawn bed one floor above the old tunnel, 6 blocks off it: a short join leg reaches the route.
  WalkedRoute deep=new WalkedRoute();
  for(int x=0;x<=20;x++) deep.step(p("ow",x,-30,0),false);
  for(int y=-29;y<=-20;y++) deep.step(p("ow",20,y,0),false);
  deep.disconnect();
  WalkedRoute.Path joined=deep.path(p("ow",4,-29,5),p("ow",20,-20,0));
  check(joined!=null && joined.join()>0 && joined.points().getFirst().y()==-30,"an off-route start one floor up within 8 blocks joins the walked route");
  check(Math.abs(joined.points().getFirst().x()-4)<=1,"the join leg aims at the nearest footstep, not one further along behind rock");
  check(deep.path(p("ow",4,-26,5),p("ow",20,-20,0))==null,"four floors off the route is no join");
  check(deep.path(p("ow",4,-30,12),p("ow",20,-20,0))==null,"twelve blocks across is no join");
  check(deep.path(p("ow",1,-30,0),p("ow",20,-20,0)).join()==0,"standing on the route needs no join leg");
  // Two remembered ways round a loop; one stretch caved in: the search leaves it out and takes the other way.
  WalkedRoute loop2=new WalkedRoute();
  for(int x=0;x<=10;x++) loop2.step(p("ow",x,64,0),false);
  for(int z=1;z<=10;z++) loop2.step(p("ow",10,64,z),false);
  for(int x=9;x>=0;x--) loop2.step(p("ow",x,64,10),false);
  for(int z=9;z>=0;z--) loop2.step(p("ow",0,64,z),false);
  loop2.disconnect();
  WalkedRoute.Path shortWay=loop2.path(p("ow",0,64,0),p("ow",10,64,3));
  check(shortWay.points().contains(p("ow",10,64,0)),"the short way round goes by the first corner");
  java.util.Set<WalkedRoute.Point> caved=loop2.around(p("ow",6,64,0),1.5);
  WalkedRoute.Path other=loop2.path(p("ow",0,64,0),p("ow",10,64,3),caved);
  check(other!=null && other.points().contains(p("ow",0,64,10)) && other.points().stream().noneMatch(caved::contains),"a blocked stretch is left out and the other remembered way is taken");
  java.util.Set<WalkedRoute.Point> both=new java.util.HashSet<>(caved);both.addAll(loop2.around(p("ow",0,64,6),1.5));
  WalkedRoute.Path past=loop2.path(p("ow",0,64,0),p("ow",10,64,3),both);
  check(past!=null && past.join()>0 && past.points().stream().noneMatch(both::contains),"with both ways blocked only a short join leg past a blocked stretch is left, never through it");
  // The way up: the nearest open-sky footstep the walked route reaches, none when the sky spot is above a fall.
  java.util.Set<WalkedRoute.Point> sky=java.util.Set.of(p("ow",20,-20,0));
  WalkedRoute.Path wayUp=deep.nearestOf(p("ow",3,-30,0),sky);
  check(wayUp!=null && wayUp.points().getLast().equals(p("ow",20,-20,0)),"the walked route reaches the remembered sky spot");
  WalkedRoute fall=new WalkedRoute();
  for(int x=0;x<=5;x++) fall.step(p("ow",x,70,0),false);
  for(int x=6;x<=10;x++) fall.step(p("ow",x,50,0),false);
  check(fall.nearestOf(p("ow",10,50,0),java.util.Set.of(p("ow",0,70,0)))==null,"a sky spot above a fall the body dropped is not walked back to");
  int v=fall.version();fall.step(p("ow",10,50,0),false);
  check(fall.version()==v,"standing still does not change the route");
  fall.step(p("ow",11,50,0),false);
  check(fall.version()>v,"a new footstep changes the route");
  // Saved with the world: the route read back walks the same way, with its hazards, and the next footstep starts a new walk.
  java.util.List<String> dims=new java.util.ArrayList<>();
  com.google.gson.JsonObject saved=r.write(1_000,dims);
  WalkedRoute back=new WalkedRoute();back.read(com.google.gson.JsonParser.parseString(saved.toString()).getAsJsonObject(),dims);
  check(back.size()==r.size(),"a saved route keeps every footstep");
  WalkedRoute.Path again=back.path(p("ow",0,64,0),p("ow",12,64,12));
  check(again!=null && again.length()==24 && again.hazards().contains("seen lava nearby"),"a saved route walks the same way with its hazards");
  check(back.path(p("ow",100,64,100),p("ow",12,64,12))==null,"a saved route keeps lives apart");
  back.step(p("ow",13,64,12),false);
  WalkedRoute.Path rejoin=back.path(p("ow",13,64,12),p("ow",0,64,0));
  check(rejoin!=null && rejoin.points().getLast().equals(p("ow",0,64,0)),"a footstep after a load walks back along the saved route");
  WalkedRoute capped=new WalkedRoute();capped.read(r.write(5,new java.util.ArrayList<>(dims)),new java.util.ArrayList<>(dims));
  check(capped.size()==5 && capped.path(p("ow",12,64,8),p("ow",12,64,12))!=null && capped.path(p("ow",0,64,0),p("ow",12,64,12))==null,"over the bound the newest footsteps are saved");
  // A footstep walked again counts as new for the save cap.
  WalkedRoute back9=new WalkedRoute();
  for(int x=0;x<10;x++) back9.step(p("ow",x,64,0),false);
  for(int x=8;x>=0;x--) back9.step(p("ow",x,64,0),false);
  WalkedRoute keptBack=new WalkedRoute();keptBack.read(back9.write(5,new java.util.ArrayList<>(dims)),new java.util.ArrayList<>(dims));
  check(keptBack.path(p("ow",4,64,0),p("ow",0,64,0))!=null && keptBack.around(p("ow",9,64,0),0.5).isEmpty() && !keptBack.around(p("ow",0,64,0),0.5).isEmpty(),"over the bound the footsteps walked last are saved, even ones walked before");
  check(back9.mark(p("ow",0,64,0),"seen lava nearby") && !back9.mark(p("ow",0,64,0),"seen lava nearby"),"a hazard reports whether it is new, so a new one is saved");
  // A save-point walk too long for one command arrives in chunks and stays one route.
  WalkedRoute chunked=new WalkedRoute();
  java.util.List<WalkedRoute.Point> first=new java.util.ArrayList<>(),second=new java.util.ArrayList<>();
  for(int x=0;x<40;x++) first.add(p("ne",x,70,0));
  for(int x=40;x<80;x++) second.add(p("ne",x,70,0));
  chunked.appendWalk(first);chunked.appendWalk(second);
  WalkedRoute.Path home=chunked.path(p("ne",79,70,0),p("ne",0,70,0));
  check(home!=null && home.points().getLast().equals(p("ne",0,70,0)),"a walk given in two chunks retraces end to end");
  WalkedRoute apart=new WalkedRoute();apart.appendWalk(first);apart.appendWalk(java.util.List.of(p("ne",200,70,0),p("ne",201,70,0)));
  check(apart.path(p("ne",201,70,0),p("ne",0,70,0))==null,"a chunk far from the last one's end starts a separate walk");
  // A resource seen again counts as new for the save cap.
  java.util.LinkedHashMap<String,com.google.gson.JsonObject> notes=new java.util.LinkedHashMap<>();
  com.google.gson.JsonObject log=new com.google.gson.JsonObject();log.addProperty("kind","wood");
  check(RouteMemory.note(notes,"a",log) && RouteMemory.note(notes,"b",log.deepCopy()) && !RouteMemory.note(notes,"a",log.deepCopy()) && notes.keySet().iterator().next().equals("b"),"a resource seen again is the newest and changes nothing");
  RouteMemory memory=RouteMemory.blank();
  com.google.gson.JsonObject file=com.google.gson.JsonParser.parseString("{\"format\":1,\"dimensions\":[\"minecraft:the_nether\"],\"footsteps\":[0,0,70,0,0,3,70,0],\"links\":[0,1,1,0],\"hazards\":[[1,\"portal transition\"]],\"sky\":[],\"portal\":[0,0,70,1],\"death\":[0,3,70,0],\"resources\":[]}").getAsJsonObject();
  memory.read(file);
  check(memory.write().equals(file),"a route memory file reads back to the same file");
  // A sky spot walked again moves to the newest end; past the 4,096 cap that order decides which spot is dropped next,
  // so it must reach the saved file at the next world save.
  RouteMemory open=RouteMemory.blank();
  for(int i=0;i<RouteMemory.SKY_FOOTSTEPS;i++) open.stoodUnderSky(p("minecraft:overworld",i,70,0));
  String stamped=open.stamp();
  open.stoodUnderSky(p("minecraft:overworld",0,70,0));
  check(!open.stamp().equals(stamped),"a sky spot walked again past the cap is saved at the next world save");
  stamped=open.stamp();
  open.stoodUnderSky(p("minecraft:overworld",0,70,0));
  check(open.stamp().equals(stamped),"standing on the newest sky spot again changes nothing");
  RouteMemory reopened=RouteMemory.blank();reopened.read(open.write());
  reopened.stoodUnderSky(p("minecraft:overworld",-1,70,0));
  com.google.gson.JsonArray keptSky=reopened.write().getAsJsonArray("sky");
  check(keptSky.size()==RouteMemory.SKY_FOOTSTEPS*4 && keptSky.get(keptSky.size()-7).getAsInt()==0 && keptSky.get(1).getAsInt()==2,"after a restart the cap drops the oldest sky spot, not the one walked again");
  // The saved text is the same JSON, byte for byte, that printing a tree of the file gives, escapes included.
  com.google.gson.JsonObject odd=new com.google.gson.JsonObject();
  com.google.gson.JsonArray oddDims=new com.google.gson.JsonArray();oddDims.add("minecraft:overworld");
  com.google.gson.JsonArray oddSteps=new com.google.gson.JsonArray();for(int value:new int[]{0,1,64,-2,0,2,64,-2}) oddSteps.add(value);
  com.google.gson.JsonArray oddLinks=new com.google.gson.JsonArray();oddLinks.add(0);oddLinks.add(1);
  com.google.gson.JsonArray oddHazard=new com.google.gson.JsonArray();oddHazard.add(1);oddHazard.add("a \"quoted\" \\ tab\t\u0001 line\u2028 é");
  com.google.gson.JsonArray oddHazards=new com.google.gson.JsonArray();oddHazards.add(oddHazard);
  odd.add("footsteps",oddSteps);odd.add("links",oddLinks);odd.add("hazards",oddHazards);
  odd.addProperty("format",1);
  com.google.gson.JsonArray oddSky=new com.google.gson.JsonArray();for(int value:new int[]{0,2,64,-2}) oddSky.add(value);
  odd.add("sky",oddSky);
  com.google.gson.JsonObject oddResource=new com.google.gson.JsonObject();
  oddResource.addProperty("blockId","minecraft:oak_log");oddResource.addProperty("x",5);oddResource.addProperty("y",70);oddResource.addProperty("z",-9);
  oddResource.addProperty("kind","wood");oddResource.addProperty("dimension","minecraft:overworld");
  com.google.gson.JsonArray oddResources=new com.google.gson.JsonArray();oddResources.add(oddResource);
  odd.add("resources",oddResources);odd.add("dimensions",oddDims);
  RouteMemory oddMemory=RouteMemory.blank();oddMemory.read(odd);
  check(oddMemory.text().equals(odd.toString()),"route memory text matches the tree print byte for byte");
  boolean refused=false;try{RouteMemory.blank().read(com.google.gson.JsonParser.parseString("{\"format\":2}").getAsJsonObject());}catch(IllegalArgumentException expected){refused=true;}
  check(refused,"a route memory file of an unknown format is refused");
  // A dug staircase down east: 5,23 -> 6,22 -> 7,21. Its way back up jumps through 7,23, above the head at the foot.
  WalkedRoute stairs=new WalkedRoute();
  stairs.step(p("ow",5,23,0),false);stairs.step(p("ow",6,22,0),false);stairs.step(p("ow",7,21,0),false);
  WalkedRoute.Proven proven=stairs.provenAround(p("ow",7,21,0),8);
  check(proven.open().contains(p("ow",7,23,0)) && proven.open().contains(p("ow",7,22,0)) && proven.open().contains(p("ow",6,24,0)),"a step down proves the lower column open at the upper step's height");
  check(proven.floors().contains(p("ow",5,22,0)) && proven.floors().contains(p("ow",6,21,0)) && !proven.open().contains(p("ow",6,21,0)),"each footstep proves its floor, never an open cell under it");
  check(!stairs.provenAround(p("ow",40,21,0),8).open().contains(p("ow",7,23,0)),"only footsteps within the radius count");
  savedRoutesAreReadAhead(memory.text());
  autosaveWritesOneRouteATick();
  return 77;
 }
 /** A bot knows its saved ways from its first look; a file not read at the start is read beside the game, and nothing is kept for its owner until then. */
 private static void savedRoutesAreReadAhead(String text) {
  java.util.UUID bot=java.util.UUID.randomUUID(),person=java.util.UUID.randomUUID(),stranger=java.util.UUID.randomUUID();
  java.nio.file.Path folder=null;
  try {
   folder=java.nio.file.Files.createTempDirectory("mineagen-routes-");
   for(java.util.UUID id:java.util.List.of(bot,person)) java.nio.file.Files.writeString(folder.resolve(id+".json"),text);
   java.nio.file.Files.writeString(folder.resolve("notes.json"),"{}");
   RouteMemory.readBots(folder,java.util.List.of(bot,stranger));
   RouteMemory own=RouteMemory.memory(bot);
   check(own.text().equals(text),"a bot's saved ways are there at its first look");
   check(RouteMemory.memory(bot)==own,"and stay the same memory");
   RouteMemory fresh=RouteMemory.memory(stranger);
   check(!fresh.text().equals(text) && RouteMemory.memory(stranger)==fresh,"a player without a file starts a memory of their own at once");
   RouteMemory theirs=RouteMemory.memory(person);
   long until=System.nanoTime()+10_000_000_000L;
   while(!theirs.text().equals(text) && System.nanoTime()<until) {java.util.concurrent.locks.LockSupport.parkNanos(1_000_000L);theirs=RouteMemory.memory(person);}
   check(theirs.text().equals(text),"saved ways not read at the start arrive a moment later");
   check(RouteMemory.memory(person)==theirs,"and are kept from then on");
   check(theirs.stamp().equals(theirs.savedStamp()),"a memory just read is not written again");
   RouteMemory.readBots(folder.resolve("none"),java.util.List.of(java.util.UUID.randomUUID()));
   check(RouteMemory.memory(bot)==own,"a world without saved ways reads nothing");
  } catch(java.io.IOException failure) {throw new AssertionError("the saved routes could not be prepared",failure);}
  finally {
   if(folder!=null) try(var files=java.nio.file.Files.list(folder)) {
    for(java.nio.file.Path file:files.toList()) java.nio.file.Files.delete(file);
    java.nio.file.Files.delete(folder);
   } catch(java.io.IOException left) {throw new AssertionError("the test folder could not be removed",left);}
  }
 }
 /** An autosave with 16 far-walked bots held one tick for tens of milliseconds: it builds one route's text a tick. Every other save writes all at once. */
 private static void autosaveWritesOneRouteATick() {
  java.nio.file.Path root=null;
  LevelStorageSource.LevelStorageAccess world=null;
  try {
   root=java.nio.file.Files.createTempDirectory("mineagen-routes-");
   world=LevelStorageSource.createDefault(root).createAccess("world");
   MinecraftServer server=server(world);
   java.nio.file.Path folder=RouteMemory.folder(server),blocked=java.nio.file.Files.writeString(root.resolve("full"),"").resolve("routes");
   RouteMemory.PLAYERS.clear();
   java.util.List<java.util.UUID> bots=new java.util.ArrayList<>();
   for(int i=0;i<4;i++) {bots.add(java.util.UUID.randomUUID());walk(bots.get(i),i);}
   RouteMemory.worldSaved(server,false,false);
   check(unsaved(bots).size()==4,"the tick that saves the world builds no route's text");
   for(int left=3;left>=0;left--) {RouteMemory.saveNext(folder);check(unsaved(bots).size()==left,"each tick after it builds one");}
   RouteMemory.finishWrites();
   for(java.util.UUID bot:bots) check(java.nio.file.Files.readString(folder.resolve(bot+".json")).equals(RouteMemory.memory(bot).text()),"and each file holds its whole route");

   int z=100;
   for(String save:java.util.List.of("flushing","asked for","before the pause behind the menu","before the pause with nobody on","of a server that did not start")) {
    for(java.util.UUID bot:bots) walk(bot,z);
    z++;
    paused(server,save.endsWith("menu"));players(server,save.endsWith("start")?null:save.endsWith("nobody on")?java.util.List.of():onlyABot());
    RouteMemory.worldSaved(server,save.equals("flushing"),save.equals("asked for"));
    check(unsaved(bots).isEmpty(),"a save "+save+" writes every route at once");
   }
   paused(server,false);players(server,onlyABot());

   for(java.util.UUID bot:bots) walk(bot,10);
   RouteMemory.saveSoon();RouteMemory.saveNext(folder);
   java.util.UUID first=bots.stream().filter(bot->!unsaved(bots).contains(bot)).findFirst().orElseThrow();
   walk(first,20);RouteMemory.saveSoon();
   for(int i=0;i<3;i++) RouteMemory.saveNext(folder);
   check(unsaved(bots).equals(java.util.List.of(first)),"a second save during the wait puts a bot already written behind those still waiting");
   RouteMemory.saveNext(folder);
   check(unsaved(bots).isEmpty(),"and writes it in its turn");

   for(java.util.UUID bot:bots) walk(bot,30);
   RouteMemory.saveSoon();
   RouteMemory.PLAYERS.remove(bots.get(0));
   RouteMemory replaced=RouteMemory.PLAYERS.put(bots.get(1),RouteMemory.blank());
   walk(bots.get(1),40);
   java.util.List<java.util.UUID> there=bots.subList(1,4);
   for(int left=2;left>=0;left--) {RouteMemory.saveNext(folder);check(unsaved(there).size()==left,"a bot that is gone takes no tick");}
   RouteMemory.finishWrites();
   String now=RouteMemory.memory(bots.get(1)).text();
   check(!now.equals(replaced.text()) && java.nio.file.Files.readString(folder.resolve(bots.get(1)+".json")).equals(now),"a memory replaced during the wait is written as it is now");

   for(java.util.UUID bot:there) walk(bot,50);
   RouteMemory.saveSoon();RouteMemory.saveNext(blocked);RouteMemory.finishWrites();
   check(unsaved(there).size()==3,"a route whose file could not be written is still unsaved");
   RouteMemory.saveSoon();for(int i=0;i<3;i++) RouteMemory.saveNext(folder);
   check(unsaved(there).isEmpty(),"and the next save tries it again");

   for(java.util.UUID bot:there) walk(bot,60);
   RouteMemory.saveSoon();RouteMemory.saveNext(folder);RouteMemory.saveAll(folder);
   check(unsaved(there).isEmpty(),"a stop during the wait writes the rest at once");
   for(java.util.UUID bot:there) walk(bot,70);
   RouteMemory.saveNext(folder);
   check(unsaved(there).size()==3,"and leaves nothing waiting");
   RouteMemory.saveAll(folder);RouteMemory.finishWrites();
   java.util.List<Object> before=there.stream().map(WalkedRouteVerification::kept).toList();
   RouteMemory.PLAYERS.clear();RouteMemory.readBots(folder,there);
   check(there.stream().map(WalkedRouteVerification::kept).toList().equals(before),"a restart in the same game reads every route back whole");
  } catch(java.io.IOException failure) {throw new AssertionError("the routes could not be saved",failure);}
  finally {
   RouteMemory.PLAYERS.clear();
   RouteMemory.finishWrites();
   // Windows does not delete the world's lock file while it is open.
   if(world!=null) world.safeClose();
   if(root!=null) try(var files=java.nio.file.Files.walk(root)) {
    for(java.nio.file.Path file:files.sorted(java.util.Comparator.reverseOrder()).toList()) java.nio.file.Files.delete(file);
   } catch(java.io.IOException left) {throw new AssertionError("the test folder could not be removed",left);}
  }
 }
 /** Only a bot is on, and nobody else: the game's ticks go on. */
 private static java.util.List<Object> onlyABot() {return java.util.List.of(blank(carpet.patches.EntityPlayerMPFake.class));}
 /** A single-player server, of which only its folder, its pause and its player list are asked. */
 private static MinecraftServer server(LevelStorageSource.LevelStorageAccess world) {
  MinecraftServer server=(MinecraftServer)blank(net.minecraft.client.server.IntegratedServer.class);
  set(MinecraftServer.class,server,"storageSource",world);
  players(server,onlyABot());
  return server;
 }
 private static void players(MinecraftServer server,java.util.List<?> on) {
  Object list=null;
  if(on!=null) {list=blank(net.minecraft.client.server.IntegratedPlayerList.class);set(net.minecraft.server.players.PlayerList.class,list,"players",on);}
  set(MinecraftServer.class,server,"playerList",list);
 }
 private static void paused(MinecraftServer server,boolean paused) {
  try {Field field=net.minecraft.client.server.IntegratedServer.class.getDeclaredField("paused");field.setAccessible(true);field.setBoolean(server,paused);}
  catch(ReflectiveOperationException moved) {throw new AssertionError(moved);}
 }
 private static Object blank(Class<?> type) {
  try {return unsafe().allocateInstance(type);}
  catch(ReflectiveOperationException refused) {throw new AssertionError(refused);}
 }
 private static void set(Class<?> owner,Object target,String name,Object value) {
  try {unsafe().putObject(target,unsafe().objectFieldOffset(owner.getDeclaredField(name)),value);}
  catch(ReflectiveOperationException moved) {throw new AssertionError(moved);}
 }
 private static sun.misc.Unsafe unsafe() throws ReflectiveOperationException {
  Field field=sun.misc.Unsafe.class.getDeclaredField("theUnsafe");field.setAccessible(true);
  return (sun.misc.Unsafe)field.get(null);
 }
 private static void walk(java.util.UUID bot,int z) {RouteMemory.remember(bot,"minecraft:overworld",java.util.List.of(new int[]{0,64,z},new int[]{1,64,z},new int[]{2,64,z}));}
 /** The footsteps in order and the links between them, whose order a restart may turn round. */
 private static Object kept(java.util.UUID bot) {
  com.google.gson.JsonObject saved=RouteMemory.memory(bot).write();
  com.google.gson.JsonArray links=saved.getAsJsonArray("links");
  java.util.Set<java.util.List<Integer>> pairs=new java.util.HashSet<>();
  for(int i=0;i<links.size();i+=2) pairs.add(java.util.List.of(links.get(i).getAsInt(),links.get(i+1).getAsInt()));
  return java.util.List.of(saved.get("footsteps"),pairs);
 }
 private static java.util.List<java.util.UUID> unsaved(java.util.List<java.util.UUID> bots) {
  return bots.stream().filter(bot->!RouteMemory.memory(bot).stamp().equals(RouteMemory.memory(bot).savedStamp())).toList();
 }
 private static WalkedRoute.Point p(String d,int x,int y,int z) {return new WalkedRoute.Point(d,x,y,z);}
 private static void check(boolean condition,String message) {if(!condition) throw new AssertionError(message);}
}
