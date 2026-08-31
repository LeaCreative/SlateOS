/**
 * Offline Medium 4x4 level baker for slate.slidepuzzle.
 * Implements SlideEngine slide/tap + StateCodec-style colour canonicalisation,
 * then samples layouts and BFS-picks a SIMULTANEOUS goal at depth 10..15.
 *
 * Usage: node tools/bake_slidepuzzle_medium4.js
 */
'use strict';

var N = 4;
var CELLS = 16;
var DEPTH_LO = 10;
var DEPTH_HI = 15;
var REACH_CAP = 60000;
var MIN_STATES = 80;

function keyOf(pos, groups) {
  return pos.join(',') + '|' + groups.join(',');
}

function cloneArr(a) {
  var o = [];
  for (var i = 0; i < a.length; i++) o[i] = a[i];
  return o;
}

function canonicalise(colours, pos) {
  // Sort positions ascending within each colour class (colours already sorted).
  var i = 0;
  while (i < pos.length) {
    var c = colours[i];
    var j = i + 1;
    while (j < pos.length && colours[j] === c) j++;
    // insertion sort [i, j)
    for (var a = i + 1; a < j; a++) {
      var v = pos[a];
      var b = a - 1;
      while (b >= i && pos[b] > v) {
        pos[b + 1] = pos[b];
        b--;
      }
      pos[b + 1] = v;
    }
    i = j;
  }
}

function applySlide(board, posIn, groupsIn, dir) {
  var pos = cloneArr(posIn);
  var groups = cloneArr(groupsIn);
  var n = board.n;
  var moverCount = board.moverCount;
  var solid = [];
  var i, g;
  for (i = 0; i < CELLS; i++) solid[i] = !!board.walls[i];
  for (g = 0; g < board.groupCount; g++) {
    solid[board.groupCells[g][groups[g]]] = true;
  }
  var occupant = [];
  for (i = 0; i < CELLS; i++) occupant[i] = -1;
  for (i = 0; i < moverCount; i++) occupant[pos[i]] = i;

  var order = [];
  for (i = 0; i < moverCount; i++) order[i] = i;
  function key(m) {
    if (dir === 0) return pos[m] / n; // UP
    if (dir === 1) return -(pos[m] / n); // DOWN
    if (dir === 2) return pos[m] % n; // LEFT
    return -(pos[m] % n); // RIGHT
  }
  for (i = 1; i < moverCount; i++) {
    var v = order[i];
    var kv = key(v);
    var j = i - 1;
    while (j >= 0 && key(order[j]) > kv) {
      order[j + 1] = order[j];
      j--;
    }
    order[j + 1] = v;
  }

  var dr = dir === 0 ? -1 : dir === 1 ? 1 : 0;
  var dc = dir === 2 ? -1 : dir === 3 ? 1 : 0;
  var anyMoved = false;
  for (var k = 0; k < moverCount; k++) {
    var mover = order[k];
    var from = pos[mover];
    var cur = from;
    occupant[cur] = -1;
    while (true) {
      var r = (cur / n) | 0;
      var c = cur % n;
      var nr = r + dr;
      var nc = c + dc;
      if (nr < 0 || nr >= n || nc < 0 || nc >= n) break;
      var next = nr * n + nc;
      if (solid[next]) break;
      if (occupant[next] >= 0) break;
      cur = next;
    }
    occupant[cur] = mover;
    if (cur !== from) {
      pos[mover] = cur;
      anyMoved = true;
    }
  }
  if (!anyMoved) return null;
  canonicalise(board.moverColours, pos);
  return { pos: pos, groups: groups };
}

function applyTap(board, posIn, groupsIn, group) {
  if (group < 0 || group >= board.groupCount) return null;
  var cells = board.groupCells[group];
  var current = groupsIn[group];
  var pos = cloneArr(posIn);
  var groups = cloneArr(groupsIn);
  for (var step = 1; step < cells.length; step++) {
    var candidate = (current + step) % cells.length;
    var target = cells[candidate];
    var covered = false;
    for (var i = 0; i < board.moverCount; i++) {
      if (pos[i] === target) {
        covered = true;
        break;
      }
    }
    if (!covered) {
      groups[group] = candidate;
      return { pos: pos, groups: groups };
    }
  }
  return null;
}

function isWin(board, pos) {
  for (var i = 0; i < board.moverCount; i++) {
    if (board.goalColour[pos[i]] !== board.moverColours[i]) return false;
  }
  return true;
}

function legalSuccessors(board, pos, groups) {
  var out = [];
  for (var d = 0; d < 4; d++) {
    var s = applySlide(board, pos, groups, d);
    if (s) out.push({ kind: 'slide', dir: d, state: s });
  }
  for (var g = 0; g < board.groupCount; g++) {
    var t = applyTap(board, pos, groups, g);
    if (t) out.push({ kind: 'tap', group: g, state: t });
  }
  return out;
}

function bfs(board, startPos, startGroups) {
  var startKey = keyOf(startPos, startGroups);
  var queue = [{ pos: startPos, groups: startGroups, depth: 0, parent: -1, move: null }];
  var seen = {};
  seen[startKey] = 0;
  var nodes = [queue[0]];
  var qi = 0;
  while (qi < queue.length && nodes.length < REACH_CAP) {
    var cur = queue[qi++];
    var succ = legalSuccessors(board, cur.pos, cur.groups);
    for (var i = 0; i < succ.length; i++) {
      var st = succ[i].state;
      var k = keyOf(st.pos, st.groups);
      if (seen[k] !== undefined) continue;
      seen[k] = cur.depth + 1;
      var node = {
        pos: st.pos,
        groups: st.groups,
        depth: cur.depth + 1,
        parent: qi - 1,
        move: succ[i],
      };
      nodes.push(node);
      queue.push(node);
    }
  }
  return { nodes: nodes, seen: seen };
}

function chebyshev(a, b) {
  var ar = (a / N) | 0,
    ac = a % N;
  var br = (b / N) | 0,
    bc = b % N;
  return Math.max(Math.abs(ar - br), Math.abs(ac - bc));
}

function sampleLayout(rng) {
  var moverCount = 3 + (rng() < 0.5 ? 0 : 1); // 3..4
  var colourCount = 2 + (rng() < 0.5 ? 0 : 1); // 2..3
  var wallFrac = 0.08 + rng() * 0.1;
  var wallTarget = Math.max(1, Math.round(wallFrac * CELLS));
  var groupCount = 1 + (rng() < 0.5 ? 0 : 1); // 1..2

  var walls = [];
  for (var i = 0; i < CELLS; i++) walls[i] = false;
  var placed = 0;
  var guard = 0;
  while (placed < wallTarget && guard++ < 200) {
    var c = (rng() * CELLS) | 0;
    if (walls[c]) continue;
    walls[c] = true;
    placed++;
  }

  var free = [];
  for (i = 0; i < CELLS; i++) if (!walls[i]) free.push(i);

  var groupCells = [];
  var groupInitial = [];
  for (var g = 0; g < groupCount; g++) {
    var a = free[(rng() * free.length) | 0];
    var candidates = [];
    for (var f = 0; f < free.length; f++) {
      if (free[f] !== a && chebyshev(free[f], a) >= 2) candidates.push(free[f]);
    }
    if (candidates.length === 0) return null;
    var b = candidates[(rng() * candidates.length) | 0];
    groupCells.push([a, b]);
    groupInitial.push(rng() < 0.5 ? 0 : 1);
  }

  var extended = {};
  for (g = 0; g < groupCount; g++) {
    extended[groupCells[g][groupInitial[g]]] = true;
  }

  var floors = [];
  for (i = 0; i < CELLS; i++) {
    if (!walls[i] && !extended[i]) floors.push(i);
  }
  if (floors.length < moverCount) return null;

  // shuffle floors
  for (i = floors.length - 1; i > 0; i--) {
    var j = (rng() * (i + 1)) | 0;
    var tmp = floors[i];
    floors[i] = floors[j];
    floors[j] = tmp;
  }
  var moverStart = floors.slice(0, moverCount);

  // colours: sorted, with at least one repeated if colourCount < moverCount
  var moverColours = [];
  for (i = 0; i < moverCount; i++) {
    moverColours.push(i % colourCount);
  }
  moverColours.sort(function (x, y) {
    return x - y;
  });

  var board = {
    n: N,
    moverCount: moverCount,
    groupCount: groupCount,
    walls: walls,
    groupCells: groupCells,
    moverColours: moverColours,
    goalColour: null, // filled later
  };

  var startPos = cloneArr(moverStart);
  canonicalise(moverColours, startPos);
  var startGroups = cloneArr(groupInitial);

  var succ0 = legalSuccessors(board, startPos, startGroups);
  if (succ0.length < 2) return null;

  return { board: board, startPos: startPos, startGroups: startGroups };
}

function mulberry32(a) {
  return function () {
    var t = (a += 0x6d2b79f5);
    t = Math.imul(t ^ (t >>> 15), t | 1);
    t ^= t + Math.imul(t ^ (t >>> 7), t | 61);
    return ((t ^ (t >>> 14)) >>> 0) / 4294967296;
  };
}

function tryBake(seed) {
  var rng = mulberry32(seed >>> 0);
  var layout = null;
  for (var attempt = 0; attempt < 80; attempt++) {
    layout = sampleLayout(rng);
    if (layout) break;
  }
  if (!layout) return null;

  var board = layout.board;
  var reach = bfs(board, layout.startPos, layout.startGroups);
  if (reach.nodes.length < MIN_STATES) return null;

  var candidates = [];
  for (var i = 1; i < reach.nodes.length; i++) {
    var n = reach.nodes[i];
    if (n.depth >= DEPTH_LO && n.depth <= DEPTH_HI) candidates.push(n);
  }
  if (candidates.length === 0) return null;

  // Prefer deeper within window, but optimalDepth is the *shortest* win for
  // the derived goalColour (same positions can win earlier under another
  // retractor config — win ignores groups).
  candidates.sort(function (a, b) {
    return b.depth - a.depth;
  });

  for (var ci = 0; ci < candidates.length; ci++) {
    var goalNode = candidates[ci];
    var goalColour = [];
    for (i = 0; i < CELLS; i++) goalColour[i] = -1;
    for (i = 0; i < board.moverCount; i++) {
      goalColour[goalNode.pos[i]] = board.moverColours[i];
    }
    board.goalColour = goalColour;

    var minWin = -1;
    for (i = 0; i < reach.nodes.length; i++) {
      var nd = reach.nodes[i];
      if (!isWin(board, nd.pos)) continue;
      if (minWin < 0 || nd.depth < minWin) minWin = nd.depth;
    }
    if (minWin < DEPTH_LO || minWin > DEPTH_HI) continue;

    return {
      seed: seed,
      n: N,
      band: 'MEDIUM',
      goalMode: 'SIMULTANEOUS',
      walls: board.walls.map(function (w) {
        return w ? 1 : 0;
      }),
      groupCells: board.groupCells,
      groupInitial: layout.startGroups,
      moverColours: board.moverColours,
      moverStart: layout.startPos,
      goalColour: goalColour,
      optimalDepth: minWin,
      reachable: reach.nodes.length,
    };
  }
  return null;
}

var best = null;
for (var seed = 1; seed <= 4000; seed++) {
  var level = tryBake(seed);
  if (!level) continue;
  if (
    !best ||
    level.optimalDepth > best.optimalDepth ||
    (level.optimalDepth === best.optimalDepth && level.reachable > best.reachable)
  ) {
    best = level;
    console.error(
      'candidate seed=' +
        seed +
        ' depth=' +
        level.optimalDepth +
        ' states=' +
        level.reachable +
        ' movers=' +
        level.moverColours.length
    );
  }
  if (best && best.optimalDepth >= 12 && best.reachable >= 120) break;
}

if (!best) {
  console.error('FAILED to bake a level');
  process.exit(1);
}
console.log(JSON.stringify(best, null, 2));
