'use strict';
var fs = require('fs');
var vm = require('vm');
var levels = JSON.parse(fs.readFileSync(__dirname + '/_levels.json', 'utf8'));
var src = fs.readFileSync(__dirname + '/bake_slidepuzzle_medium4.js', 'utf8');
src = src.replace(/var best = null;[\s\S]*$/, '');
var s = { console: console, process: process };
vm.runInNewContext(src + '\nthis.isWin=isWin;this.bfs=bfs;', s);
levels.forEach(function (lev, idx) {
  var board = {
    n: 4,
    moverCount: lev.moverColours.length,
    groupCount: lev.groupCells.length,
    walls: lev.walls.map(Boolean),
    groupCells: lev.groupCells,
    moverColours: lev.moverColours,
    goalColour: lev.goalColour,
  };
  var reach = s.bfs(board, lev.moverStart.slice(), lev.groupInitial.slice());
  var found = null;
  for (var i = 0; i < reach.nodes.length; i++) {
    if (s.isWin(board, reach.nodes[i].pos)) {
      found = reach.nodes[i];
      break;
    }
  }
  var ok = found && found.depth === lev.optimalDepth;
  console.log(
    'L' +
      idx +
      ' firstWin=' +
      (found ? found.depth : 'none') +
      ' claimed=' +
      lev.optimalDepth +
      ' ok=' +
      !!ok
  );
  if (!ok) process.exitCode = 1;
});
