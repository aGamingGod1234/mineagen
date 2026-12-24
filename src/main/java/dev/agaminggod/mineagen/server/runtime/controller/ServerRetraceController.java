package dev.agaminggod.mineagen.server.runtime.controller;

import dev.agaminggod.mineagen.server.perception.RouteMemory;
import dev.agaminggod.mineagen.server.perception.WalkedRoute;
import java.util.function.BiPredicate;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerPlayer;

/** Follows remembered turns; each leg uses ordinary travel's current sight, lava brake, brink and construction. */
public final class ServerRetraceController implements ServerController {
 private final String dimension;
 private final double x,y,z,tolerance;
 private final long timeoutMs,startedAt;
 private final boolean build;
 private final String stop;
 private final Float health;
 private final BiPredicate<ServerPlayer,BlockPos> modify;
 private WalkedRoute.Path path;
 private int index,legEnd;
 private boolean lookedOut;
 private ServerController leg;
 private final java.util.function.IntFunction<ServerController> shaft;
 private ServerNavigationController portalLeg;
 private long portalSince;
 private double startRemaining = Double.NaN;
 private String resumeArguments;
 private static final org.slf4j.Logger LOGGER=org.slf4j.LoggerFactory.getLogger(ServerRetraceController.class);
 /** Column shortcut: how high a remembered footstep overhead may be, the route it must save, and the look up to see the gap. */
 static final int SHORTCUT_RISE=12, SHORTCUT_LOOK_TICKS=30;
 static final double SHORTCUT_MARGIN=4.0D;
 private final java.util.Set<WalkedRoute.Point> shortcutRefused=new java.util.HashSet<>();
 private java.util.List<WalkedRoute.Point> shortcuts=java.util.List.of();
 private WalkedRoute.Point shortcut,shortcutsFrom;
 private WalkedRoute.Path beforeShortcut;
 private int beforeIndex;
 private int shortcutLook;
 private int buriedChecks;
 /** Remembered footsteps around waypoints a leg of this retrace could not reach; searches leave them out. */
 private final java.util.Set<WalkedRoute.Point> blocked=new java.util.HashSet<>();
 private int replans;
 /** How many times one retrace searches its remembered route again around a stretch it could not walk before handing back. */
 static final int MAX_REPLANS=3;
 /** How far around an unreachable waypoint remembered footsteps count as the same blocked stretch. */
 static final double BLOCKED_RADIUS=1.5D;
 public ServerRetraceController resumeWith(String arguments) { resumeArguments=arguments; return this; }

 /** With travel.backOnTrail, else null. */
 private final BackOnTrail own=BackOnTrail.enabled()?new BackOnTrail():null;
 private ServerTravelController.Descent digs;
 private boolean ownWay;
 private float stairsHealth;
 private int stairsFood,stairsTicks;
 /** The staircases a leg may dig with travel.backOnTrail. */
 public ServerRetraceController digsWith(ServerTravelController.Descent digs) { this.digs=digs; return this; }

 public ServerRetraceController(String dimension,double x,double y,double z,double tolerance,long timeoutMs,boolean build,String stop,Float health,BiPredicate<ServerPlayer,BlockPos> modify,java.util.function.IntFunction<ServerController> shaft,long startedAt) {
  this.dimension=dimension;this.x=x;this.y=y;this.z=z;this.tolerance=tolerance;this.timeoutMs=timeoutMs;this.build=build;this.stop=stop;this.health=health;this.modify=modify;this.shaft=shaft;this.startedAt=startedAt;
 }
 @Override public TickResult tick(ServerPlayer p,long nowEpochMs) {
  if(path==null) {
   path=RouteMemory.of(p).path(p,dimension,x,y,z,blocked);
   // After a climb up a column the route is rebuilt from wherever the body ended; with no footing there yet, keep
   // following the walked route it had (its arrival checks pick up from the body's new place).
   if(path==null && beforeShortcut!=null) {path=beforeShortcut;index=beforeIndex;legEnd=beforeIndex;}
   beforeShortcut=null;
   if(path==null) return TickResult.failed("NO_ROUTE","No walked route connects this position to the target"+(blocked.isEmpty()?"":" around the stretches already found blocked")
     +" (no remembered footstep within "+(int)WalkedRoute.JOIN_REACH+" blocks across and "+WalkedRoute.JOIN_FLOORS+" floors leads there); no straight-line replacement attempted",0);
  }
  if(Double.isNaN(startRemaining)) startRemaining=remaining(p);
  if(nowEpochMs - startedAt >= timeoutMs) return TickResult.timedOut("TRAVEL_TIMEOUT",timeoutMessage(p, "Retrace deadline reached"),progress());
  while(index<path.points().size()) {
   WalkedRoute.Point next=path.points().get(index);
   if(!next.dimension().equals(RouteMemory.point(p).dimension()) || index+1<path.points().size() && !next.dimension().equals(path.points().get(index+1).dimension())) {
    if (leg!=null) {leg.cancel(p);leg=null;}
    ownWay=false;
    WalkedRoute.Point source=next.dimension().equals(RouteMemory.point(p).dimension()) ? next : path.points().get(index-1);
    if(portalLeg==null) {
     portalSince=nowEpochMs;
     portalLeg=new ServerNavigationController(new net.minecraft.world.phys.Vec3(source.x()+0.5,source.y(),source.z()+0.5),0.2,false,nowEpochMs,Math.min(20_000,timeoutMs-(nowEpochMs-startedAt)));
    }
    TickResult crossing=portalLeg.tick(p,nowEpochMs);
    if(crossing.state()==State.RUNNING) return TickResult.running(progress());
    if(crossing.state()!=State.SUCCEEDED) return new TickResult(crossing.state(),crossing.reasonCode(),"Retrace portal: "+crossing.message(),progress());
    // Nether portals take four seconds of contact; hold still after navigation releases its inputs.
    portalLeg.cancel(p);
    if(nowEpochMs-portalSince>15_000) return TickResult.failed("NO_ROUTE","Remembered portal reached but no crossing occurred; inspect the current portal",progress());
    return TickResult.running(progress());
   }
   WalkedRoute.Point following=index+1<path.points().size()?path.points().get(index+1):null;
   boolean verticalNext=following!=null && next.dimension().equals(following.dimension()) && next.x()==following.x() && next.z()==following.z() && next.y()!=following.y();
   double arrival=verticalNext && !p.onClimbable()?0.3:1.15;
   double d=Math.sqrt(Math.pow(p.getX()-(next.x()+0.5),2)+Math.pow(p.getY()-next.y(),2)+Math.pow(p.getZ()-(next.z()+0.5),2));
   if(shortcut==null && (leg==null || legEnd==index) && reachedWaypoint(d,arrival,p.getY()-next.y(),p.onGround() || p.isInWater() || p.onClimbable())) { if(ServerTravelController.DEBUG) LOGGER.info("RETRACE_AT {}/{} {} y={} ground={} d={} leg={}",index,path.points().size(),next,String.format(java.util.Locale.ROOT,"%.2f",p.getY()),p.onGround(),String.format(java.util.Locale.ROOT,"%.2f",d),leg!=null); if(leg!=null) leg.cancel(p);leg=null;ownWay=false;lookedOut=false;index++;continue; }
   if(own!=null && shortcut==null && (leg==null || legEnd==index) && p.isInWater()
     && BackOnTrail.sameWater(Math.hypot(p.getX()-(next.x()+0.5),p.getZ()-(next.z()+0.5)),p.getY()-next.y(),1.15) && atSurface(p,next)) {
    LOGGER.info("[back on trail] at {} passes {}: it swam there, now it stands in the same water",RouteMemory.point(p),next);
    if(leg!=null) leg.cancel(p);
    leg=null;ownWay=false;lookedOut=false;index++;continue;
   }
   if(leg==null && shortcut==null && !lookedOut && skipBuriedEnabled() && buried(p,next)) {
    if(ServerTravelController.DEBUG) LOGGER.info("RETRACE_BURIED {}/{} {} is filled in; heading for the next footstep",index,path.points().size(),next);
    index++;continue;
   }
   if(leg==null && !lookedOut) {
    TickResult looking=startShortcut(p,nowEpochMs);
    if(looking!=null) return looking;
   }
   if(leg==null) {
    if(!lookedOut) legEnd=index;
    WalkedRoute.Point feet=RouteMemory.point(p);
    boolean rememberedClimb=RouteMemory.of(p).climbable(next);
    if(!lookedOut && rememberedClimb && (verticalNext || next.y()!=feet.y())) {
     while(legEnd+1<path.points().size()) {
      WalkedRoute.Point rung=path.points().get(legEnd+1);
      if(!rung.dimension().equals(next.dimension()) || rung.x()!=next.x() || rung.z()!=next.z()) break;
      legEnd++;
     }
     // Ordinary navigation ends on support, so continue through the rungs to the remembered landing.
     if(legEnd+1<path.points().size() && path.points().get(legEnd+1).dimension().equals(next.dimension()) && Math.abs(path.points().get(legEnd+1).y()-path.points().get(legEnd).y())<=1) legEnd++;
    }
    WalkedRoute.Point target=path.points().get(legEnd);
    double horizontal=Math.hypot(target.x()+0.5-p.getX(),target.z()+0.5-p.getZ());
    boolean alignVertical=verticalNext && Math.abs(p.getY()-target.y())<=0.6;
    // The join leg from off the route has no remembered footing: path-find to the footstep through what the body sees.
    boolean joining=index==0 && path.join()>0;
    boolean navigate=lookedOut || rememberedClimb || p.onClimbable() || alignVertical || joining;
    // First see the remembered ladder from adjacent ground; the navigation goal is its supported landing.
    if(own!=null && !own.mayTurn()) {
     LOGGER.info("[back on trail] at {} sets off without having turned to {}",RouteMemory.point(p),target);
    } else if(rememberedClimb && !p.onClimbable() && !lookedOut) {
     if(!ServerLookController.turnToward(p,new net.minecraft.world.phys.Vec3(next.x()+0.5,p.getY()+1.0,next.z()+0.5))) return TickResult.running(progress());
    } else if(navigate && horizontal>0.4 && Math.abs(p.getY()-target.y())<=2 && !ServerLookController.turnToward(p,new net.minecraft.world.phys.Vec3(target.x()+0.5,target.y()+1.0,target.z()+0.5))) return TickResult.running(progress());
    boolean down=target.y()<p.getY()-0.6 && horizontal<0.8;
    if(ServerTravelController.DEBUG) LOGGER.info("RETRACE_LEG {}..{}/{} from {} to {} by {}",index,legEnd,path.points().size(),RouteMemory.point(p),target,navigate?"navigation":down && build?"shaft down":"travel");
    double height=height(p,target);
    leg=navigate ? new ServerNavigationController(new net.minecraft.world.phys.Vec3(target.x()+0.5,height,target.z()+0.5),height<target.y()?1.0:verticalNext?0.2:0.3,false,nowEpochMs,timeoutMs-(nowEpochMs-startedAt)) : down && build ? shaft.apply(target.y()) : new ServerTravelController(target.x()+0.5,height,target.z()+0.5,1,timeoutMs-(nowEpochMs-startedAt),build,stop,health,modify,nowEpochMs).routeLeg();
    if(own!=null) own.begins();
   }
   TickResult result=leg.tick(p,nowEpochMs);
   if(own!=null && shortcut==null && result.state()==State.RUNNING && paces(p)) result=TickResult.failed("STALLED_IN_PLACE","No nearer to the footstep for "+BackOnTrail.PACE_TICKS/20+" s",progress());
   if(ownWay && result.state()==State.RUNNING && leg instanceof ServerDigController) {
    TickResult ordered=stairsStop(p);
    if(ordered!=null) result=ordered;
   }
   // From the old floor the inside of a fill is unseen; walking up onto it shows the footstep is gone.
   boolean passBuried=shortcut==null && !ownWay && legEnd==index && skipBuriedEnabled();
   if(result.state()==State.RUNNING) {
    // A lava retreat, its watch or a fight report RUNNING; cutting them would drop the escape and its warning.
    if(!passBuried || leg instanceof ServerTravelController travel && travel.inSafetyRecovery() || ++buriedChecks%10!=0 || !buried(p,next)) return TickResult.running(progress());
    result=null;
   }
   leg.cancel(p);leg=null;
   if(ownWay) {
    ownWay=false;
    boolean there=result.state()==State.SUCCEEDED && BackOnTrail.GOT_THERE.contains(result.reasonCode());
    LOGGER.info("[back on trail] {} at {}: {}",there?"got there":"gave out",RouteMemory.point(p),result.reasonCode());
    // From where it ended the ordinary leg goes on to the same footstep.
    if(there) {lookedOut=false;return TickResult.running(progress());}
    // Its own time ran out, not the order's; a staircase that came out under open sky is not home yet either.
    if(result.state()==State.SUCCEEDED && !result.reasonCode().equals(BackOnTrail.SEEN)) result=TickResult.failed(result.reasonCode(),result.message(),progress());
    if(result.state()==State.TIMED_OUT && nowEpochMs-startedAt<timeoutMs) result=TickResult.failed("NO_ROUTE",result.message(),progress());
   }
   // Only a leg that could not get there is passed on; damage, health, food and hostile stops still go back to the model.
   if(passBuried && (result==null || result.state()!=State.SUCCEEDED && BURIED_LEG_STOPS.contains(result.reasonCode())) && buried(p,next)) {
    if(ServerTravelController.DEBUG) LOGGER.info("RETRACE_BURIED {}/{} {} is filled in; leg {}",index,path.points().size(),next,result==null?"cut short":"stopped "+result.reasonCode());
    lookedOut=false;index++;continue;
   }
   if(result==null) return TickResult.running(progress());
   if(shortcut!=null) {
    WalkedRoute.Point took=shortcut;shortcut=null;
    if(result.reasonCode().equals("TRAVEL_TIMEOUT")) return TickResult.timedOut("TRAVEL_TIMEOUT",timeoutMessage(p, result.message()),progress());
    boolean arrived=result.state()==State.SUCCEEDED && (result.reasonCode().equals("ARRIVED") || result.reasonCode().equals("DESTINATION_REACHED"));
    if(!arrived && !SHORTCUT_GIVE_UP.contains(result.reasonCode())) return legStopped(result,index,path.points().size(),took,progress());
    if(!arrived) shortcutRefused.add(took);
    if(ServerTravelController.DEBUG) LOGGER.info("RETRACE_SHORTCUT {} {} {}",arrived?"climbed to":"gave up on",took,arrived?"":result.reasonCode()+" "+result.message());
    // The walked route from here, wherever the climb ended: the body's own footsteps up the column are on it.
    beforeShortcut=path;beforeIndex=index;path=null;index=0;legEnd=0;lookedOut=false;
    return TickResult.running(progress());
   }
   WalkedRoute.Point completed=path.points().get(legEnd);
   if(result.reasonCode().equals("REACHED_FRONTIER") && legEnd>index && !lookedOut && Math.abs(p.getY()-completed.y())<=2) {lookedOut=true;return TickResult.running(progress());}
   if(result.reasonCode().equals("TRAVEL_TIMEOUT")) return TickResult.timedOut("TRAVEL_TIMEOUT",timeoutMessage(p, result.message()),progress());
   if(result.state()!=State.SUCCEEDED) {
    if(startOwnWay(p,result,completed,nowEpochMs)) return TickResult.running(progress());
    TickResult again=replan(p,result,completed);
    if(again!=null) return again;
    return legStopped(result,index,path.points().size(),completed,progress());
   }
   boolean shaftDone=own!=null && BackOnTrail.shaftDone(result.reasonCode());
   if(shaftDone) LOGGER.info("[back on trail] at {} goes on after the shaft down to {}",RouteMemory.point(p),completed);
   if(!shaftDone && !result.reasonCode().equals("ARRIVED") && !result.reasonCode().equals("DESTINATION_REACHED")) return result;
   if(legEnd==index && d>1.75 && Math.abs(p.getY()-next.y())>1.2) return TickResult.failed("NO_ROUTE","Remembered vertical step needs rebuilding; waypoint "+next,progress()).withNextWaypoint(cell(next));
   index=legEnd+1;lookedOut=false;
  }
  // A death can be between sampled footsteps. Finish the short last leg with normal travel's arrival band.
  if(Math.hypot(p.getX()-x,p.getZ()-z)>tolerance || Math.abs(p.getY()-y)>Math.max(3,tolerance)) {
   if(leg==null) leg=new ServerTravelController(x,y,z,tolerance,timeoutMs-(nowEpochMs-startedAt),build,stop,health,modify,nowEpochMs);
   TickResult result=leg.tick(p,nowEpochMs);
   if(result.state()==State.RUNNING) return TickResult.running(progress());
   leg.cancel(p);leg=null;
   if(result.reasonCode().equals("TRAVEL_TIMEOUT")) return TickResult.timedOut("TRAVEL_TIMEOUT",timeoutMessage(p, result.message()),progress());
   if(result.state()!=State.SUCCEEDED || !result.reasonCode().equals("ARRIVED")) return result;
  }
  return TickResult.succeeded("ARRIVED","Retraced "+Math.round(path.length())+" blocks along "+path.points().size()+" remembered waypoints; target "+x+","+y+","+z);
 }
 /** Near, level and on its feet: mid-jump up a stair the body is level with the step while still over the one below. */
 static boolean reachedWaypoint(double distance,double arrival,double aboveWaypoint,boolean onFeet) {
  return onFeet && distance<=arrival && Math.abs(aboveWaypoint)<=0.6;
 }
 /**
  * The height a leg makes for: a footstep left by swimming lies in the air over the water, where no leg can end and
  * toward which it would dig up, so it makes for the surface under it.
  */
 private double height(ServerPlayer p,WalkedRoute.Point to) { return own!=null && atSurface(p,to)?to.y()-BackOnTrail.AFLOAT:to.y(); }
 /**
  * A footstep left by swimming: a body at the surface floats at y 62.6 and is remembered at 63, over the water, where
  * nobody can stand.
  */
 private static boolean atSurface(ServerPlayer p,WalkedRoute.Point at) {
  MinecraftNavigationWorld seen=new MinecraftNavigationWorld(p.level(),p);
  net.minecraft.world.level.block.state.BlockState feet=seen.stateAt(new BlockPos(at.x(),at.y(),at.z())),under=seen.stateAt(new BlockPos(at.x(),at.y()-1,at.z()));
  return feet!=null && under!=null && feet.getFluidState().isEmpty() && under.getFluidState().is(net.minecraft.tags.FluidTags.WATER)
   && under.getCollisionShape(p.level(),new BlockPos(at.x(),at.y()-1,at.z())).isEmpty();
 }
 /**
  * A remembered footstep now seen filled by a full block (own stairs, gravel): nobody can stand there, so retrace goes
  * on to the next.
  */
 private static boolean buried(ServerPlayer p,WalkedRoute.Point at) {
  if(!at.dimension().equals(RouteMemory.point(p).dimension()) || RouteMemory.of(p).climbable(at)) return false;
  MinecraftNavigationWorld seen=new MinecraftNavigationWorld(p.level(),p);
  return buriedCells(fullBlock(seen,p,new BlockPos(at.x(),at.y(),at.z())),fullBlock(seen,p,new BlockPos(at.x(),at.y()+1,at.z())));
 }
 static boolean buriedCells(Boolean feetFull,Boolean headFull) {return Boolean.TRUE.equals(feetFull) || Boolean.TRUE.equals(headFull);}
 private static Boolean fullBlock(MinecraftNavigationWorld seen,ServerPlayer p,BlockPos cell) {
  net.minecraft.world.level.block.state.BlockState state=seen.stateAt(cell);
  if(state==null) return null;
  return state.getFluidState().isEmpty() && net.minecraft.world.level.block.Block.isShapeFullBlock(state.getCollisionShape(p.level(),cell));
 }
 /** Leg stops that mean the footstep could not be reached, the only ones a filled-in footstep may explain. */
 static final java.util.Set<String> BURIED_LEG_STOPS=java.util.Set.of("NO_ROUTE","STALLED_IN_PLACE","PATH_BLOCKED","REACHED_FRONTIER","NO_SEEN_ROUTE","NO_STANDABLE_PATH");
 static boolean skipBuriedEnabled() {return dev.agaminggod.mineagen.server.Switches.get("travel.skipBuried");}
 /** Shortcut leg stops that only mean this column does not work: the walked route is still there to follow. */
 static final java.util.Set<String> SHORTCUT_GIVE_UP=java.util.Set.of("NO_ROUTE","BUILD_FAILED","OUT_OF_BLOCKS","TUNNEL_FLOODED","TUNNEL_LAVA_PLUGGED","ORE_TOOL_REQUIRED","NO_TOOL","TOOL_WORN","PATH_BLOCKED","STALLED_IN_PLACE","SURFACE_NOT_FOUND");

 /**
  * A remembered footstep straight overhead, much shorter than the walked loop: pillar to it when the column is seen
  * open, dry and away from lava.
  */
 private TickResult startShortcut(ServerPlayer p,long nowEpochMs) {
  if(!build || p.onClimbable() || TravelBuilder.blockSlot(p)<0) return null;
  WalkedRoute.Point feet=RouteMemory.point(p);
  if(!feet.dimension().equals(dimension)) return null;
  if(!feet.equals(shortcutsFrom)) {
   shortcutsFrom=feet;shortcutLook=0;
   shortcuts=RouteMemory.of(p).columnShortcuts(p,dimension,x,y,z,SHORTCUT_RISE,SHORTCUT_MARGIN,shortcutRefused);
  }
  if(shortcuts.isEmpty()) return null;
  MinecraftNavigationWorld seen=new MinecraftNavigationWorld(p.level(),p);
  boolean unseen=false;String refusal=null;
  for(WalkedRoute.Point at:shortcuts) {
   String why=columnRefusal(seen,p,feet,at);
   if(why==null) {
    shortcut=at;shortcuts=java.util.List.of();
    if(ServerTravelController.DEBUG) LOGGER.info("RETRACE_SHORTCUT from {} pillar to {}",feet,at);
    leg=new ServerTravelController(at.x()+0.5,at.y(),at.z()+0.5,1,timeoutMs-(nowEpochMs-startedAt),build,stop,health,modify,nowEpochMs).routeLeg();
    return null;
   }
   if(why.startsWith("unseen")) unseen=true;
   if(refusal==null) refusal=why;
  }
  if(unseen && shortcutLook++<SHORTCUT_LOOK_TICKS) {
   ServerLookController.turnToward(p,new net.minecraft.world.phys.Vec3(feet.x()+0.5,p.getEyeY()+8.0,feet.z()+0.5));
   return TickResult.running(progress());
  }
  if(ServerTravelController.DEBUG) LOGGER.info("RETRACE_SHORTCUT from {} refused: {}",feet,refusal);
  shortcutRefused.addAll(shortcuts);shortcuts=java.util.List.of();
  return null;
 }
 /** Why the column from the feet up to the footstep's headroom cannot be pillared, or null when it is seen open. */
 static String columnRefusal(MinecraftNavigationWorld seen,ServerPlayer p,WalkedRoute.Point feet,WalkedRoute.Point at) {
  for(int cy=feet.y()+1;cy<=at.y()+1;cy++) {
   BlockPos cell=new BlockPos(feet.x(),cy,feet.z());
   net.minecraft.world.level.block.state.BlockState state=seen.stateAt(cell);
   if(state==null) return "unseen "+cell.toShortString();
   if(!state.getFluidState().isEmpty()) return "fluid at "+cell.toShortString();
   if(!state.getCollisionShape(p.level(),cell).isEmpty()) return "blocked at "+cell.toShortString();
   if(TravelBuilder.seenLavaBeside(seen,cell)) return "lava beside "+cell.toShortString();
  }
  return null;
 }
 /**
  * A leg that could not reach its waypoint: search the remembered route again without that stretch, as a player goes
  * round by another known way.
  */
 private TickResult replan(ServerPlayer p,TickResult result,WalkedRoute.Point unreachable) {
  if(!(own!=null?own.goesRound(result.reasonCode()):REPLAN_STOPS.contains(result.reasonCode())) || replans>=MAX_REPLANS) return null;
  java.util.Set<WalkedRoute.Point> without=new java.util.HashSet<>(blocked);
  without.addAll(RouteMemory.of(p).around(unreachable,BLOCKED_RADIUS));
  without.add(unreachable);
  WalkedRoute.Path again=RouteMemory.of(p).path(p,dimension,x,y,z,without);
  if(ServerTravelController.DEBUG) LOGGER.info("RETRACE_REPLAN {} after {} toward {} from {} leaving out {}: {}",replans+1,result.reasonCode(),unreachable,RouteMemory.point(p),without,again==null?"no other remembered way":again.points().size()+" waypoints, join "+again.join()+" at "+again.points().getFirst()+"; route around here "+RouteMemory.of(p).around(RouteMemory.point(p),3));
  if(again==null) return null;
  if(own!=null) LOGGER.info("[back on trail] at {} takes another part of its trail at {}: {} toward {}",RouteMemory.point(p),again.points().getFirst(),result.reasonCode(),unreachable);
  blocked.clear();blocked.addAll(without);
  replans++;
  path=again;index=0;legEnd=0;lookedOut=false;
  return TickResult.running(progress());
 }
 /** With travel.backOnTrail: digs, then builds to the footstep the leg could not walk to. False when that is used up or not allowed. */
 private boolean startOwnWay(ServerPlayer p,TickResult result,WalkedRoute.Point to,long nowEpochMs) {
  if(own==null || !build || digs==null) return false;
  BackOnTrail.Way way=own.next(to,to.y()-p.getY(),result.reasonCode());
  if(way==null) return false;
  long left=Math.min(BackOnTrail.WAY_MS,Math.max(1L,timeoutMs-(nowEpochMs-startedAt)));
  try {
   leg=way==BackOnTrail.Way.STAIRS?digs.dig(to.y(),to.x(),to.z(),left)
     :new ServerTravelController(to.x()+0.5,height(p,to),to.z()+0.5,1,left,build,stop,health,modify,nowEpochMs).routeLeg().descend(digs);
  } catch(dev.agaminggod.mineagen.agent.AgentDomainException refused) {
   LOGGER.info("[back on trail] at {}: {} toward {} refused: {}",RouteMemory.point(p),way,to,refused.code());
   return false;
  }
  LOGGER.info("[back on trail] at {}: {} toward {} after {}",RouteMemory.point(p),way,to,result.reasonCode());
  own.begins();
  ownWay=true;
  stairsHealth=p.getHealth();stairsFood=p.getFoodData().getFoodLevel();stairsTicks=0;
  return true;
 }
 /** The order's own stops, which a bare staircase does not know: its health, its food and the block it looks for. */
 private TickResult stairsStop(ServerPlayer p) {
  // Stopping on the way out of the water would leave the body in it.
  if(leg instanceof ServerDigController wet && wet.gettingOut()) return null;
  if(health!=null && p.getHealth()<=health && stairsHealth>health) return TickResult.failed("LOW_HEALTH",String.format(java.util.Locale.ROOT,"Health fell to %.1f (minHealth %.1f)",p.getHealth(),health),progress());
  int food=p.getFoodData().getFoodLevel();
  if(food<=ServerTravelController.SPRINT_FOOD && stairsFood>ServerTravelController.SPRINT_FOOD) return TickResult.failed("LOW_FOOD","Food fell to "+food+"; sprinting needs more than "+ServerTravelController.SPRINT_FOOD,progress());
  if(stop==null || ++stairsTicks%20!=0) return null;
  BlockPos seen=ServerTravelController.sees(p,stop,ServerTravelController.bucketFluid(stop));
  return seen==null?null:TickResult.succeeded(BackOnTrail.SEEN,stop+" seen at "+seen.toShortString()+", "+Math.round(Math.sqrt(seen.distToCenterSqr(p.getEyePosition())))+" blocks away");
 }
 /** What a reflex did with the body is not the leg's: with travel.backOnTrail a hit already answered does not end the walk. */
 @Override public void resumed(ServerPlayer p) {
  if(own==null) return;
  own.begins();
  if(leg!=null) leg.resumed(p);
  if(portalLeg!=null) portalLeg.resumed(p);
 }
 /** Whether the leg has long come no nearer to its footstep; never while it gets out of lava, fights, digs its own stairs or builds, or in the air. */
 private boolean paces(ServerPlayer p) {
  WalkedRoute.Point to=path.points().get(legEnd);
  boolean busy=leg instanceof ServerTravelController travel?travel.inSafetyRecovery() || travel.digging() || travel.building():!(leg instanceof ServerNavigationController);
  return own.paces(to,p.position().distanceTo(new net.minecraft.world.phys.Vec3(to.x()+0.5,to.y(),to.z()+0.5)),busy) && (p.onGround() || p.isInWater());
 }
 /** Leg stops that mean the waypoint could not be reached from here; damage, health, food and hostile stops are not. */
 static final java.util.Set<String> REPLAN_STOPS=java.util.Set.of("NO_ROUTE","STALLED_IN_PLACE","PATH_BLOCKED","NO_SEEN_ROUTE","NO_STANDABLE_PATH");
 /** A leg that stopped short: its own state and reason, the leg target in the message and as nextWaypoint. */
 static TickResult legStopped(TickResult result,int index,int count,WalkedRoute.Point target,double progress) {
  return new TickResult(result.state(),result.reasonCode(),"Retrace "+index+"/"+count+" toward "+target+": "+result.message(),progress).withNextWaypoint(cell(target));
 }
 private static BlockPos cell(WalkedRoute.Point point) {return new BlockPos(point.x(),point.y(),point.z());}
 private double remaining(ServerPlayer p) {
  WalkedRoute.Point from=RouteMemory.point(p);
  double total=0;
  double fx=p.getX(),fy=p.getY(),fz=p.getZ();String dim=from.dimension();
  for(int i=index;i<path.points().size();i++) {
   WalkedRoute.Point next=path.points().get(i);
   if(dim.equals(next.dimension())) total+=Math.sqrt(Math.pow(next.x()+0.5-fx,2)+Math.pow(next.y()-fy,2)+Math.pow(next.z()+0.5-fz,2));
   fx=next.x()+0.5;fy=next.y();fz=next.z()+0.5;dim=next.dimension();
  }
  if(dim.equals(dimension)) total+=Math.sqrt(Math.pow(x-fx,2)+Math.pow(y-fy,2)+Math.pow(z-fz,2));
  return total;
 }
 private String timeoutMessage(ServerPlayer p,String why) {
  double left=remaining(p);
  String args=resumeArguments==null ? "{x:"+x+",y:"+y+",z:"+z+",retrace:true,timeoutMs:"+timeoutMs+"}" : resumeArguments;
  String text=timeoutText(why,index,path.points().size(),p.getX(),p.getY(),p.getZ(),startRemaining-left,left,args);
  cancel(p);return text;
 }
 static String timeoutText(String why,int done,int count,double x,double y,double z,double covered,double left,String args) {
  return String.format(java.util.Locale.ROOT,"%s; completed %d/%d waypoints; at %.1f,%.1f,%.1f; covered %.1f route blocks; %.1f route blocks remaining including final approach",why,done,count,x,y,z,covered,left);
 }
 private double progress() {return path==null?0:Math.min(0.99,(double)index/Math.max(1,path.points().size()));}
 @Override public void cancel(ServerPlayer p) {if(leg!=null) leg.cancel(p);if(portalLeg!=null) portalLeg.cancel(p);}
}
