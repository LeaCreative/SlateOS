/**
 * Slide Puzzle — Medium 4x4 SIMULTANEOUS (SlidePuzzle rules on the watch).
 *
 * Draws: 4x4 grid (floors, walls, goal tints, extended retractors, movers),
 *        turns/par header, Undo / Reset / Next footer buttons. Win banner.
 * Does:  swipe slides all movers (SlideEngine order); tap an extended
 *        retractor to actuate its group; Undo / Reset / Next. Left swipe is
 *        a game move (manifest swipeBack=false) — leave with the side button
 *        (BACK 0x06), not swipe-left. Three pre-baked Medium levels
 *        (forward-BFS goals, depth 13–14). Personal best = min turns, keyed
 *        per level in storage.
 * Perms: storage — best-turn persistence only (no settings).
 * Budget: ~16 cell rects + movers + 3 buttons + text. No generation/BFS at
 *        runtime; loops bounded by N=4 / moverCount≤4 / undo≤32.
 *
 * Downloaded JavaScript only — never dex/JAR/.so.
 */
(function (global) {
  'use strict';

  var N = 4;
  var CELLS = 16;
  var UNDO_CAP = 32;
  // Compact baked Medium×4 SIMULTANEOUS levels (tools/bake_slidepuzzle_medium4.js).
  var LEVELS = [
    {
      w: [0, 0, 0, 0, 1, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1],
      g: [
        [9, 7],
        [14, 5]
      ],
      gi: [0, 0],
      mc: [0, 0, 1, 1],
      ms: [6, 12, 7, 10],
      gc: [-1, 1, 1, -1, -1, 0, -1, -1, -1, -1, -1, 0, -1, -1, -1, -1],
      opt: 14
    },
    {
      w: [0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1, 0, 0, 0, 1, 0],
      g: [
        [6, 8],
        [1, 13]
      ],
      gi: [1, 0],
      mc: [0, 0, 1, 1],
      ms: [7, 11, 4, 5],
      gc: [-1, -1, -1, 1, 0, 1, -1, -1, -1, -1, -1, -1, 0, -1, -1, -1],
      opt: 13
    },
    {
      w: [0, 0, 0, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1, 0, 0, 0],
      g: [[6, 0]],
      gi: [0],
      mc: [0, 0, 1, 1],
      ms: [10, 13, 5, 14],
      gc: [-1, 0, -1, -1, -1, 1, -1, -1, -1, -1, 0, -1, -1, -1, 1, -1],
      opt: 14
    }
  ];

  var OX = 16;
  var OY = 22;
  var CELL = 48;
  var GAP = 2;
  var ELEM_UNDO = 20;
  var ELEM_RESET = 21;
  var ELEM_NEXT = 22;

  var levelIndex = 0;
  var turns = 0;
  var won = false;
  var pos = [];
  var groups = [];
  var undo = [];
  var bestCache = {};

  function cloneArr(a) {
    var o = [];
    for (var i = 0; i < a.length; i++) o[i] = a[i];
    return o;
  }

  function level() {
    return LEVELS[levelIndex];
  }

  function board() {
    var L = level();
    return {
      n: N,
      moverCount: L.mc.length,
      groupCount: L.g.length,
      walls: L.w,
      groupCells: L.g,
      moverColours: L.mc,
      goalColour: L.gc
    };
  }

  function canonicalise(colours, p) {
    var i = 0;
    while (i < p.length) {
      var c = colours[i];
      var j = i + 1;
      while (j < p.length && colours[j] === c) j++;
      for (var a = i + 1; a < j; a++) {
        var v = p[a];
        var b = a - 1;
        while (b >= i && p[b] > v) {
          p[b + 1] = p[b];
          b--;
        }
        p[b + 1] = v;
      }
      i = j;
    }
  }

  function applySlide(b, posIn, groupsIn, dir) {
    var p = cloneArr(posIn);
    var g = cloneArr(groupsIn);
    var solid = [];
    var i;
    for (i = 0; i < CELLS; i++) solid[i] = !!b.walls[i];
    for (i = 0; i < b.groupCount; i++) solid[b.groupCells[i][g[i]]] = true;
    var occupant = [];
    for (i = 0; i < CELLS; i++) occupant[i] = -1;
    for (i = 0; i < b.moverCount; i++) occupant[p[i]] = i;

    var order = [];
    for (i = 0; i < b.moverCount; i++) order[i] = i;
    function key(m) {
      if (dir === 0) return (p[m] / N) | 0;
      if (dir === 1) return -((p[m] / N) | 0);
      if (dir === 2) return p[m] % N;
      return -(p[m] % N);
    }
    for (i = 1; i < b.moverCount; i++) {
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
    for (var k = 0; k < b.moverCount; k++) {
      var mover = order[k];
      var from = p[mover];
      var cur = from;
      occupant[cur] = -1;
      while (true) {
        var r = (cur / N) | 0;
        var c = cur % N;
        var nr = r + dr;
        var nc = c + dc;
        if (nr < 0 || nr >= N || nc < 0 || nc >= N) break;
        var next = nr * N + nc;
        if (solid[next]) break;
        if (occupant[next] >= 0) break;
        cur = next;
      }
      occupant[cur] = mover;
      if (cur !== from) {
        p[mover] = cur;
        anyMoved = true;
      }
    }
    if (!anyMoved) return null;
    canonicalise(b.moverColours, p);
    return { pos: p, groups: g };
  }

  function applyTap(b, posIn, groupsIn, group) {
    if (group < 0 || group >= b.groupCount) return null;
    var cells = b.groupCells[group];
    var current = groupsIn[group];
    var p = cloneArr(posIn);
    var g = cloneArr(groupsIn);
    for (var step = 1; step < cells.length; step++) {
      var candidate = (current + step) % cells.length;
      var target = cells[candidate];
      var covered = false;
      for (var i = 0; i < b.moverCount; i++) {
        if (p[i] === target) {
          covered = true;
          break;
        }
      }
      if (!covered) {
        g[group] = candidate;
        return { pos: p, groups: g };
      }
    }
    return null;
  }

  function isWin(b, p) {
    for (var i = 0; i < b.moverCount; i++) {
      if (b.goalColour[p[i]] !== b.moverColours[i]) return false;
    }
    return true;
  }

  function bestKey() {
    return 'best_' + levelIndex;
  }

  function loadBest() {
    if (bestCache[levelIndex] !== undefined) return bestCache[levelIndex];
    var raw = slate.store.get(bestKey());
    var n = parseInt(raw, 10);
    if (isNaN(n) || n < 1 || n > 999) n = 0;
    bestCache[levelIndex] = n;
    return n;
  }

  function saveBestIfNeeded() {
    var prev = loadBest();
    if (prev === 0 || turns < prev) {
      bestCache[levelIndex] = turns;
      return slate.store.set(bestKey(), String(turns));
    }
    return null;
  }

  function pushUndo() {
    if (undo.length >= UNDO_CAP) undo.shift();
    undo.push({ pos: cloneArr(pos), groups: cloneArr(groups), turns: turns });
  }

  function resetLevel() {
    var L = level();
    pos = cloneArr(L.ms);
    groups = cloneArr(L.gi);
    turns = 0;
    won = false;
    undo = [];
  }

  function cellXY(cell) {
    var r = (cell / N) | 0;
    var c = cell % N;
    return {
      x: OX + c * (CELL + GAP),
      y: OY + r * (CELL + GAP)
    };
  }

  function extendedAt(cell) {
    var L = level();
    for (var i = 0; i < L.g.length; i++) {
      if (L.g[i][groups[i]] === cell) return true;
    }
    return false;
  }

  function groupAtExtended(cell) {
    var L = level();
    for (var i = 0; i < L.g.length; i++) {
      if (L.g[i][groups[i]] === cell) return i;
    }
    return -1;
  }

  function face() {
    var L = level();
    var b = board();
    var best = loadBest();
    var head =
      'M' +
      (levelIndex + 1) +
      ' ' +
      turns +
      '/' +
      L.opt +
      (best ? ' B' + best : '');
    if (won) head = 'Win! ' + turns + (best && turns <= best ? ' *' : '');

    return slate.ui.displayList(function (dl) {
      dl.palette(0, 0x0000);
      dl.palette(1, 0xffff);
      dl.palette(2, 0x2124);
      dl.palette(3, 0x4208);
      dl.palette(4, 0x0410);
      dl.palette(5, 0x50a0);
      dl.palette(6, 0x001f);
      dl.palette(7, 0xf800);
      dl.palette(8, 0xad55);
      dl.palette(9, 0x8410);
      dl.palette(10, 0x07e0);
      dl.clear(slate.PAL(0));

      dl.textScaled(1, 120, 4, 'CENTER', slate.PAL(won ? 10 : 1), 2, head);

      var cell;
      for (cell = 0; cell < CELLS; cell++) {
        var xy = cellXY(cell);
        var fill = slate.PAL(2);
        if (L.w[cell]) fill = slate.PAL(3);
        else if (L.gc[cell] === 0) fill = slate.PAL(4);
        else if (L.gc[cell] === 1) fill = slate.PAL(5);
        if (extendedAt(cell)) fill = slate.PAL(8);
        dl.element(cell + 1, xy.x, xy.y, CELL, CELL, function () {
          dl.rect(xy.x, xy.y, CELL, CELL, fill, slate.FILL);
        });
      }

      for (var m = 0; m < b.moverCount; m++) {
        var mxy = cellXY(pos[m]);
        var pad = 6;
        dl.rectRound(
          mxy.x + pad,
          mxy.y + pad,
          CELL - pad * 2,
          CELL - pad * 2,
          6,
          slate.PAL(b.moverColours[m] === 0 ? 6 : 7),
          slate.FILL
        );
      }

      dl.element(ELEM_UNDO, 8, 210, 70, 26, function () {
        dl.rectRound(8, 210, 70, 26, 4, slate.PAL(9), slate.FILL);
        dl.textScaled(1, 43, 216, 'CENTER', slate.PAL(0), 2, 'Undo');
      });
      dl.element(ELEM_RESET, 85, 210, 70, 26, function () {
        dl.rectRound(85, 210, 70, 26, 4, slate.PAL(9), slate.FILL);
        dl.textScaled(1, 120, 216, 'CENTER', slate.PAL(0), 2, 'Reset');
      });
      dl.element(ELEM_NEXT, 162, 210, 70, 26, function () {
        dl.rectRound(162, 210, 70, 26, 4, slate.PAL(9), slate.FILL);
        dl.textScaled(1, 197, 216, 'CENTER', slate.PAL(0), 2, 'Next');
      });
      dl.commit();
    });
  }

  function pushFace(extra) {
    var out = [{ type: 'inputHandled' }, slate.invalidate(), { type: 'pushDisplayList', displayListBase64: face() }];
    if (extra) {
      for (var i = 0; i < extra.length; i++) out.push(extra[i]);
    }
    return out;
  }

  function afterMove(next) {
    if (!next) return pushFace();
    pushUndo();
    pos = next.pos;
    groups = next.groups;
    turns++;
    var extra = [];
    if (isWin(board(), pos)) {
      won = true;
      var save = saveBestIfNeeded();
      if (save) extra.push(save);
    }
    return pushFace(extra);
  }

  global.onFocus = function () {
    levelIndex = 0;
    bestCache = {};
    resetLevel();
    slate.log('info', 'slidepuzzle focus levels=' + LEVELS.length);
    return face();
  };

  global.render = function () {
    return face();
  };

  global.onBlur = function () {
    return [];
  };

  global.onInput = function (ev) {
    if (!ev) return [];
    if (ev.op === 0x06) {
      return [{ type: 'relinquishFocus' }, { type: 'inputHandled' }];
    }

    if (ev.elemId === ELEM_UNDO) {
      if (undo.length === 0) return [{ type: 'inputHandled' }];
      var prev = undo.pop();
      pos = prev.pos;
      groups = prev.groups;
      turns = prev.turns;
      won = isWin(board(), pos);
      return pushFace();
    }
    if (ev.elemId === ELEM_RESET) {
      resetLevel();
      return pushFace();
    }
    if (ev.elemId === ELEM_NEXT) {
      levelIndex = (levelIndex + 1) % LEVELS.length;
      resetLevel();
      return pushFace();
    }

    if (won) return [{ type: 'inputHandled' }];

    // Swipe: UP=0 DOWN=1 LEFT=2 RIGHT=3 — matches SlideEngine directions.
    if (ev.op === 0x03) {
      var dir = ev.dir | 0;
      if (dir < 0 || dir > 3) return [{ type: 'inputHandled' }];
      return afterMove(applySlide(board(), pos, groups, dir));
    }

    // Tap cell: actuate retractor if that cell is currently extended.
    if (ev.elemId >= 1 && ev.elemId <= CELLS) {
      var cell = (ev.elemId | 0) - 1;
      var gi = groupAtExtended(cell);
      if (gi < 0) return [{ type: 'inputHandled' }];
      return afterMove(applyTap(board(), pos, groups, gi));
    }

    return [];
  };
})(globalThis);
