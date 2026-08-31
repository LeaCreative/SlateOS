/** Collect 3 Medium 4x4 levels; depends on bake helpers via duplicated loop. */
'use strict';
var fs = require('fs');
var vm = require('vm');
var src = fs.readFileSync(__dirname + '/bake_slidepuzzle_medium4.js', 'utf8');
// Strip the driver at the bottom and expose tryBake
src = src.replace(/var best = null;[\s\S]*$/, '');
var sandbox = { console: console, process: process, module: {}, exports: {} };
vm.runInNewContext(src + '\nthis.tryBake = tryBake;', sandbox);
var collected = [];
var seen = {};
for (var seed = 1; seed <= 8000 && collected.length < 3; seed++) {
  var level = sandbox.tryBake(seed);
  if (!level) continue;
  var sig =
    level.walls.join('') +
    '|' +
    level.moverStart.join(',') +
    '|' +
    level.goalColour.join(',') +
    '|' +
    JSON.stringify(level.groupCells);
  if (seen[sig]) continue;
  seen[sig] = 1;
  collected.push(level);
  console.error(
    'keep #' +
      collected.length +
      ' seed=' +
      seed +
      ' depth=' +
      level.optimalDepth +
      ' states=' +
      level.reachable
  );
}
var out = JSON.stringify(collected, null, 2);
require('fs').writeFileSync(__dirname + '/_levels.json', out, 'utf8');
console.log(out);
