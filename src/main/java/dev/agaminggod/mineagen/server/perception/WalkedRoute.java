package dev.agaminggod.mineagen.server.perception;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.util.*;

/** A graph of actual footsteps, never a map of unseen terrain. Disconnected lives do not invent an edge. */
public final class WalkedRoute {
 static final String CLIMBABLE="climbable route: no construction needed while ladder/vine is intact";
 public record Point(String dimension, int x, int y, int z) {
  public double distance(Point b) { return dimension.equals(b.dimension) ? Math.sqrt(Math.pow(x-b.x,2)+Math.pow(y-b.y,2)+Math.pow(z-b.z,2)) : Double.POSITIVE_INFINITY; }
 }
 /** join: how far the body stood off the remembered route where it joined it (0 when it stood on it). */
 public record Path(List<Point> points, double length, Set<String> hazards, double join) {}
 /** Footsteps in the order last walked, so a saved route keeps the newest when it must drop some. */
 private final Map<Point, Set<Point>> edges = new LinkedHashMap<>();
 private final Map<Point, Set<String>> hazards = new HashMap<>();
 private Point previous;
 private boolean portal;
 private int version;
 /** Changes whenever a footstep or link is added, so a search over the route can be cached until it does. */
 public int version() { return version; }
 public void disconnect() { previous = null; portal = false; }
 /** The last footstep of the last save-point walk, so a walk given in several commands stays one route. */
 private Point walkTail;
 /**
  * Save-point setup: footsteps walked in order, linked as if walked now. A walk too long for one command arrives in
  * chunks; a chunk that starts within a step of the last one's end continues it instead of starting a separate piece.
  */
 public void appendWalk(List<Point> walk) {
  disconnect();
  if (walk.isEmpty()) return;
  if (walkTail != null && edges.containsKey(walkTail) && walkTail.dimension.equals(walk.getFirst().dimension) && walkTail.distance(walk.getFirst()) <= 5) previous = walkTail;
  for (Point at : walk) step(at, false);
  walkTail = walk.getLast();
  disconnect();
 }
 public void step(Point at, boolean atPortal) {
  Set<Point> links = edges.get(at);
  if (links == null) { edges.put(at, new LinkedHashSet<>()); version++; }
  // Walked again: it moves to the newest end, so the save cap never drops it as old. The route itself is unchanged.
  else if (!at.equals(previous)) { edges.remove(at); edges.put(at, links); }
  if (previous != null && !previous.equals(at)) {
   if (previous.dimension.equals(at.dimension) && previous.distance(at) <= 5) connect(previous, at, true, !atPortal && !portal);
   else if (!previous.dimension.equals(at.dimension) && portal) {
    connect(previous, at, !at.dimension.equals("minecraft:the_end") && !previous.dimension.equals("minecraft:the_end"),false);
    mark(previous, "portal transition"); mark(at, "portal transition");
   }
  }
  previous = at; portal = atPortal;
 }
 private void connect(Point a, Point b, boolean reverse, boolean walked) {
  if (edges.get(a).add(b)) version++;
  if (reverse && edges.get(b).add(a)) version++;
  if (walked && a.dimension.equals(b.dimension) && a.x==b.x && a.z==b.z && a.y!=b.y) { mark(a,"shaft: existing ladder/water if intact; blocks to pillar up; water bucket and pickaxe to reopen downward"); mark(b,"shaft: existing ladder/water if intact; blocks to pillar up; water bucket and pickaxe to reopen downward"); }
  if (walked && a.dimension.equals(b.dimension) && a.distance(b)>1.75) { mark(a,"jump or gap: blocks may be needed on return"); mark(b,"jump or gap: blocks may be needed on return"); }
  if (walked && a.dimension.equals(b.dimension) && Math.abs(a.y-b.y)>1) { mark(a,"vertical step: blocks may be needed on return"); mark(b,"vertical step: blocks may be needed on return"); }
 }
 /** True when the hazard is new at this footstep. */
 public boolean mark(Point at, String hazard) { return hazards.computeIfAbsent(at, k -> new LinkedHashSet<>()).add(hazard); }
 public int size() { return edges.size(); }
 public boolean climbable(Point at) { return hazards.getOrDefault(at,Set.of()).contains(CLIMBABLE); }
 public Path path(Point from, Point target) { return path(from, target, Set.of()); }
 /** The walked way from the body to the remembered footstep nearest the target, leaving out the footsteps in avoid. */
 public Path path(Point from, Point target, Set<Point> avoid) {
  Point end = nearest(target, 2.5, avoid);
  if (end == null) return null;
  return search(from, end::equals, target, avoid);
 }
 /** The walked way from the body to the nearest (by walked length) of the goal footsteps, or null when none connects. */
 public Path nearestOf(Point from, Set<Point> goals) {
  if (goals.isEmpty()) return null;
  return search(from, goals::contains, null, Set.of());
 }
 /**
  * Off the route, how far the body may stand from a remembered footstep it joins: a short seen-terrain leg, a few blocks
  * across and up to three floors up or down (a respawn bed beside the old tunnel, a drop, a cave floor below it).
  */
 public static final double JOIN_REACH=8.0D;
 public static final int JOIN_FLOORS=3;
 /** A join leg costs far more than walking the same length of remembered route: its footing is unseen and the rock
  * between may have no way through, while the nearest footstep is the one most likely joined by an opening. A room test
  * (a bed pocket joined to its corridor by a step) found a 1.5 weight aimed the leg at a footstep further along, behind
  * rock; each floor is a climb or drop. */
 static final double JOIN_WEIGHT=4.0D, JOIN_FLOOR_COST=3.0D;
 private Path search(Point from, java.util.function.Predicate<Point> goal, Point target, Set<Point> avoid) {
  // The body standing on the remembered route (within 2 blocks, the same floor) joins it as before. Portal exits and
  // bed spawns vary within a small area: only when no such footstep leads on does a short join leg to a nearby
  // footstep, up to JOIN_FLOORS up or down, start the way. Every joining leg still needs fresh visible footing in the
  // controller; this is not a claim that the terrain between is open.
  Path walked = search(from, goal, target, avoid, false);
  return walked != null ? walked : search(from, goal, target, avoid, true);
 }
 private Path search(Point from, java.util.function.Predicate<Point> goal, Point target, Set<Point> avoid, boolean join) {
  Map<Point, Double> costs = new HashMap<>(); Map<Point, Point> parent = new HashMap<>();
  record Pending(Point at, double cost) {}
  PriorityQueue<Pending> queue = new PriorityQueue<>(Comparator.comparingDouble(Pending::cost));
  for(Point entry:edges.keySet()) {
   if(avoid.contains(entry) || !entry.dimension.equals(from.dimension)) continue;
   double cost=joinCost(from,entry,join);
   if(Double.isFinite(cost)) {costs.put(entry,cost);queue.add(new Pending(entry,cost));}
  }
  if(queue.isEmpty()) return null;
  Point end=null;
  while (!queue.isEmpty()) {
   Pending p=queue.remove();
   if (p.cost > costs.get(p.at)) continue;
   if (goal.test(p.at)) {end=p.at;break;}
   for (Point next: edges.get(p.at)) {
    if (avoid.contains(next)) continue;
    double d=p.at.dimension.equals(next.dimension)?p.at.distance(next):8;
    double cost=p.cost+d;
    if (cost >= costs.getOrDefault(next,Double.POSITIVE_INFINITY)) continue;
    costs.put(next,cost); parent.put(next,p.at); queue.add(new Pending(next,cost));
   }
  }
  if (end == null) return null;
  List<Point> full=new ArrayList<>(); Set<String> risks=new LinkedHashSet<>();
  for (Point at=end; at!=null; at=parent.get(at)) { full.add(at); risks.addAll(hazards.getOrDefault(at,Set.of())); }
  Collections.reverse(full);
  // A dug stair is remembered as drop-in-place then step forward (or step then drop), so every stair step reads as a
  // straight-up waypoint. Walk it as the stair it is: drop the corner footstep when the body's way passes through the
  // corner's own open cells (rise in the corner's column then step out, or step into it then drop), never a ladder rung.
  List<Point> walk=new ArrayList<>();
  for (Point p: full) {
   if (walk.size()>=2 && stairCorner(walk.get(walk.size()-2),walk.getLast(),p) && !climbable(walk.getLast())) walk.removeLast();
   walk.add(p);
  }
  List<Point> compact=new ArrayList<>();
  for (Point p: walk) {
   if (compact.size()>=2) {
    Point a=compact.get(compact.size()-2),b=compact.getLast();
    if (a.dimension.equals(p.dimension) && b.dimension.equals(p.dimension) && a.distance(p)<=4
      && (b.x-a.x)*(p.z-b.z)==(b.z-a.z)*(p.x-b.x)
      && (b.y-a.y)*(p.x-b.x)==(b.x-a.x)*(p.y-b.y)
      && (b.y-a.y)*(p.z-b.z)==(b.z-a.z)*(p.y-b.y)
      && (b.x-a.x)*(p.x-b.x)+(b.y-a.y)*(p.y-b.y)+(b.z-a.z)*(p.z-b.z)>0) compact.removeLast();
   }
   compact.add(p);
  }
  double joined=from.distance(full.getFirst());
  double walked=joined+(target==null?0:end.distance(target));
  for(int i=1;i<full.size();i++) if(full.get(i-1).dimension.equals(full.get(i).dimension)) walked+=full.get(i-1).distance(full.get(i));
  return new Path(List.copyOf(compact),walked,Set.copyOf(risks),join?joined:0);
 }
 /** The cost of starting the route at entry: on it (within 2, same floor) or, for a join, a weighted short leg to it. */
 static double joinCost(Point from, Point entry, boolean join) {
  double gap=from.distance(entry);
  if(!join) return gap<=2.0 && entry.y==from.y ? gap : Double.POSITIVE_INFINITY;
  double across=Math.hypot(entry.x-from.x,entry.z-from.z);
  int floors=Math.abs(entry.y-from.y);
  if(across>JOIN_REACH || floors>JOIN_FLOORS) return Double.POSITIVE_INFINITY;
  return JOIN_WEIGHT*across+JOIN_FLOOR_COST*floors;
 }
 /** Whether the body stood (or swam or climbed) in this cell at some point this life or an earlier one. */
 public boolean contains(Point at) { return edges.containsKey(at); }
 /** Remembered footsteps within radius of at: the stretch of route around a waypoint a leg could not reach. */
 public Set<Point> around(Point at, double radius) {
  Set<Point> out=new HashSet<>();
  for(Point p:edges.keySet()) if(p.distance(at)<=radius) out.add(p);
  return out;
 }
 /**
  * The route as saved with the world: the newest maxFootsteps footsteps (oldest first) as flat [dimension, x, y, z]
  * rows, the links between kept footsteps as index pairs, and their hazards. dims collects the dimension names.
  */
 JsonObject write(int maxFootsteps, List<String> dims) {
  List<Point> kept=new ArrayList<>(edges.keySet());
  if(kept.size()>maxFootsteps) kept=kept.subList(kept.size()-maxFootsteps,kept.size());
  Map<Point,Integer> index=new HashMap<>();
  JsonArray steps=new JsonArray(), links=new JsonArray(), marks=new JsonArray();
  for(Point p:kept) { index.put(p,index.size()); writePoint(steps,p,dims); }
  for(Point p:kept) for(Point next:edges.get(p)) { Integer to=index.get(next); if(to!=null) { links.add(index.get(p)); links.add(to); } }
  for(Point p:kept) for(String hazard:hazards.getOrDefault(p,Set.of())) { JsonArray m=new JsonArray(); m.add(index.get(p)); m.add(hazard); marks.add(m); }
  JsonObject out=new JsonObject(); out.add("footsteps",steps); out.add("links",links); out.add("hazards",marks); return out;
 }
 /** Adds a saved route (see write); the next footstep starts a new walk, never a link from the last saved one. */
 void read(JsonObject in, List<String> dims) {
  List<Point> steps=readPoints(in.getAsJsonArray("footsteps"),dims);
  for(Point p:steps) edges.putIfAbsent(p,new LinkedHashSet<>());
  JsonArray links=in.getAsJsonArray("links");
  for(int i=0;i+1<links.size();i+=2) edges.get(steps.get(links.get(i).getAsInt())).add(steps.get(links.get(i+1).getAsInt()));
  for(var e:in.getAsJsonArray("hazards")) { JsonArray m=e.getAsJsonArray(); mark(steps.get(m.get(0).getAsInt()),m.get(1).getAsString()); }
  disconnect(); version++;
 }
 static void writePoint(JsonArray out, Point p, List<String> dims) {
  int d=dims.indexOf(p.dimension); if(d<0) { d=dims.size(); dims.add(p.dimension); }
  out.add(d); out.add(p.x); out.add(p.y); out.add(p.z);
 }
 static List<Point> readPoints(JsonArray flat, List<String> dims) {
  if(flat.size()%4!=0) throw new IllegalArgumentException("footsteps are not [dimension, x, y, z] rows");
  List<Point> out=new ArrayList<>(flat.size()/4);
  for(int i=0;i<flat.size();i+=4) out.add(new Point(dims.get(flat.get(i).getAsInt()),flat.get(i+1).getAsInt(),flat.get(i+2).getAsInt(),flat.get(i+3).getAsInt()));
  return out;
 }
 static boolean stairCorner(Point a,Point b,Point p) {
  if (!a.dimension.equals(b.dimension) || !b.dimension.equals(p.dimension)) return false;
  boolean up=a.x==b.x && a.z==b.z && b.y==a.y+1 && p.y==b.y && Math.abs(p.x-b.x)+Math.abs(p.z-b.z)==1;
  boolean down=a.y==b.y && Math.abs(a.x-b.x)+Math.abs(a.z-b.z)==1 && p.x==b.x && p.z==b.z && p.y==b.y-1;
  return up || down;
 }
 /**
  * Remembered footsteps straight above from (same column, at most maxRise higher) whose walked way on to the target is
  * shorter than from's by more than the climb to them plus margin: the stair seen overhead through a gap a later tunnel
  * opened, reached by pillaring instead of walking the loop round to it. Best saving first; skip lists points to leave out.
  */
 public List<Point> columnShortcuts(Point from, Point target, int maxRise, double margin, Set<Point> skip) {
  List<Point> above=new ArrayList<>();
  for(Point at:edges.keySet()) if(at.dimension.equals(from.dimension) && at.x==from.x && at.z==from.z && at.y>from.y && at.y-from.y<=maxRise && !skip.contains(at)) above.add(at);
  if(above.isEmpty()) return List.of();
  // One search backwards from the target's end covers every candidate: the walked cost from each footstep to it.
  Point end=nearest(target,2.5,Set.of());
  if(end==null) return List.of();
  Map<Point,List<Point>> incoming=new HashMap<>();
  for(Map.Entry<Point,Set<Point>> e:edges.entrySet()) for(Point next:e.getValue()) incoming.computeIfAbsent(next,k->new ArrayList<>()).add(e.getKey());
  Map<Point,Double> toEnd=new HashMap<>();
  record Pending(Point at,double cost) {}
  PriorityQueue<Pending> queue=new PriorityQueue<>(Comparator.comparingDouble(Pending::cost));
  toEnd.put(end,0.0);queue.add(new Pending(end,0.0));
  while(!queue.isEmpty()) {
   Pending p=queue.remove();
   if(p.cost>toEnd.get(p.at)) continue;
   for(Point prev:incoming.getOrDefault(p.at,List.of())) {
    double cost=p.cost+(prev.dimension.equals(p.at.dimension)?prev.distance(p.at):8);
    if(cost>=toEnd.getOrDefault(prev,Double.POSITIVE_INFINITY)) continue;
    toEnd.put(prev,cost);queue.add(new Pending(prev,cost));
   }
  }
  double here=walkedFrom(from,toEnd);
  if(!Double.isFinite(here)) return List.of();
  record Saving(Point at,double saved) {}
  List<Saving> found=new ArrayList<>();
  for(Point at:above) {
   double saved=here-walkedFrom(at,toEnd)-(at.y-from.y);
   if(saved>margin) found.add(new Saving(at,saved));
  }
  found.sort(Comparator.comparingDouble(Saving::saved).reversed());
  List<Point> out=new ArrayList<>();
  for(Saving s:found) out.add(s.at());
  return out;
 }
 /** The walked cost from a standing point to the search's end, joining the route as path() does (same height, within 2). */
 private double walkedFrom(Point from,Map<Point,Double> toEnd) {
  double best=Double.POSITIVE_INFINITY;
  for(Point entry:edges.keySet()) {
   double gap=from.distance(entry);
   Double rest=toEnd.get(entry);
   if(gap<=2.0 && entry.y==from.y && rest!=null) best=Math.min(best,gap+rest);
  }
  return best;
 }
 private Point nearest(Point p,double limit,Set<Point> avoid) {
  if (edges.containsKey(p) && !avoid.contains(p)) return p;
  Point best=null; double d=limit;
  for (Point at:edges.keySet()) { double next=at.distance(p); if(next<d && !avoid.contains(at)) {d=next;best=at;} }
  return best;
 }
}
