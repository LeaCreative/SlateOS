/**
 * Calendar JS — next events from the phone calendar.
 *
 * Draws: loading/error screens; one day per screen (4 launcher-sized rows,
 *        scale-2 5x7); header "Cal" + date; swipe UP/DOWN changes day (or
 *        pages within a day that has more than 4 events).
 * Does:  onFocus → slate.calendar.fetch({ limit: 12 }); BACK stops.
 * Perms: calendar — CalendarContract on the phone.
 * Budget: 4 outline rows + title; bounded loops only.
 *
 * Downloaded JavaScript only — never dex/JAR/.so.
 */
(function (global) {
  'use strict';

  var VISIBLE = 4;
  var ROW_H = 44;
  var ROW_PITCH = 48;
  var ROW_X = 8;
  var ROW_W = 224;
  var ROW_Y0 = 40;
  // Font 1 (5x7) at scale 2 — same as launcher row labels. ~16 glyphs fit.
  var TITLE_CHARS = 16;
  var FETCH_LIMIT = 12;
  // EMIT_TOUCH | HAPTIC — tap buzz when Vibrations are on.
  var ROW_FLAGS = 0x01 | 0x04;
  var MONTHS = ['Jan', 'Feb', 'Mar', 'Apr', 'May', 'Jun',
    'Jul', 'Aug', 'Sep', 'Oct', 'Nov', 'Dec'];

  var mode = 'loading';
  var items = [];
  var days = []; // [{ key, label, items: [...] }]
  var detail = '';
  var dayIndex = 0;
  var rowOffset = 0;

  function trunc(s, n) {
    s = String(s || '');
    if (s.length <= n) return s;
    if (n <= 3) return s.substring(0, n);
    return s.substring(0, n - 3) + '...';
  }

  function fmtTime(ms) {
    var d = new Date(ms);
    var h = d.getHours();
    var m = d.getMinutes();
    return (h < 10 ? '0' : '') + h + ':' + (m < 10 ? '0' : '') + m;
  }

  function dayKey(ms) {
    var d = new Date(ms);
    var y = d.getFullYear();
    var m = d.getMonth() + 1;
    var day = d.getDate();
    return y + '-' + (m < 10 ? '0' : '') + m + '-' + (day < 10 ? '0' : '') + day;
  }

  function dayLabel(ms) {
    var d = new Date(ms);
    return d.getDate() + ' ' + MONTHS[d.getMonth()];
  }

  function rebuildDays() {
    days = [];
    var map = {};
    var i;
    for (i = 0; i < items.length && i < FETCH_LIMIT; i++) {
      var it = items[i];
      var ms = it.startMs || 0;
      var key = dayKey(ms);
      var bucket = map[key];
      if (!bucket) {
        bucket = { key: key, label: dayLabel(ms), items: [] };
        map[key] = bucket;
        days.push(bucket);
      }
      if (bucket.items.length < 32) bucket.items.push(it);
    }
    if (dayIndex >= days.length) dayIndex = Math.max(0, days.length - 1);
    rowOffset = 0;
  }

  function currentDay() {
    if (dayIndex < 0 || dayIndex >= days.length) return null;
    return days[dayIndex];
  }

  function statusScreen(t, sub) {
    return slate.ui.displayList(function (b) {
      b.palette(0, 0x0000);
      b.palette(1, 0xffff);
      b.palette(2, 0xfd20);
      b.clear(slate.PAL(0));
      b.textScaled(1, 120, 88, 'CENTER', slate.PAL(1), 2, trunc(t, 16));
      if (sub) b.textScaled(1, 120, 128, 'CENTER', slate.PAL(2), 1, trunc(sub, 28));
      b.commit();
    });
  }

  function listScreen() {
    var day = currentDay();
    var dayItems = day ? day.items : [];
    return slate.ui.displayList(function (b) {
      b.palette(0, 0x0000);
      b.palette(1, 0xffff);
      b.palette(2, 0x8410);
      b.clear(slate.PAL(0));
      b.textScaled(1, 8, 10, 'LEFT', slate.PAL(1), 2, 'Cal');
      b.textScaled(1, 56, 10, 'LEFT', slate.PAL(2), 2,
        trunc(day ? day.label : '', 12));
      // SHORT pulse on each painted day/page (motor off if Vibrations disabled).
      b.haptic(1);
      if (!day || dayItems.length === 0) {
        b.textScaled(1, 120, 110, 'CENTER', slate.PAL(2), 2, 'No upcoming');
      } else {
        var i;
        for (i = 0; i < VISIBLE; i++) {
          (function (idx, top) {
            if (idx >= dayItems.length) return;
            var it = dayItems[idx];
            var line = trunc(
              (it.allDay ? 'ALL ' : fmtTime(it.startMs) + ' ') + (it.title || ''),
              TITLE_CHARS,
            );
            b.element(i + 1, ROW_X, top, ROW_W, ROW_H, ROW_FLAGS, function () {
              b.rectRound(ROW_X, top, ROW_W, ROW_H, 8, slate.PAL(1), 1);
              b.textScaled(1, ROW_X + 10, top + 14, 'LEFT', slate.PAL(1), 2, line);
            });
          })(rowOffset + i, ROW_Y0 + i * ROW_PITCH);
        }
        if (days.length > 1 || dayItems.length > VISIBLE) {
          b.textScaled(1, 120, 228, 'CENTER', slate.PAL(2), 1,
            (dayIndex + 1) + '/' + days.length);
        }
      }
      b.commit();
    });
  }

  function screen() {
    if (mode === 'loading') return statusScreen('Cal', 'Fetching...');
    if (mode === 'denied') return statusScreen('Need calendar', detail || 'Grant in Permissions');
    if (mode === 'error') return statusScreen('Calendar failed', detail);
    return listScreen();
  }

  function pushScreen() {
    return [{ type: 'pushDisplayList', displayListBase64: screen() }];
  }

  global.onFocus = function () {
    mode = 'loading';
    items = [];
    days = [];
    detail = '';
    dayIndex = 0;
    rowOffset = 0;
    return pushScreen().concat([slate.calendar.fetch({ limit: FETCH_LIMIT })]);
  };

  global.onBlur = function () {
    return [slate.calendar.stop()];
  };

  global.onEvent = function (source, data) {
    if (source !== 'calendar') return [];
    var o;
    try { o = typeof data === 'string' ? JSON.parse(data) : data; } catch (e) { return []; }
    if (!o || !o.type) return [];
    if (o.type === 'status') {
      mode = o.state === 'denied' ? 'denied' : (o.state === 'loading' ? 'loading' : 'error');
      detail = o.detail || '';
      dayIndex = 0;
      rowOffset = 0;
      days = [];
      return pushScreen();
    }
    if (o.type === 'events') {
      mode = 'list';
      items = o.items || [];
      dayIndex = 0;
      rowOffset = 0;
      rebuildDays();
      return pushScreen();
    }
    return [];
  };

  global.onInput = function (ev) {
    if (ev && ev.op === 0x06) {
      return [
        slate.calendar.stop(),
        { type: 'relinquishFocus' },
        { type: 'inputHandled' }
      ];
    }

    // Swipe: UP=0 DOWN=1. Within a day first, then adjacent days.
    if (ev && ev.op === 0x03 && mode === 'list' && days.length > 0) {
      var dir = ev.dir | 0;
      var day = currentDay();
      var n = day ? day.items.length : 0;
      if (dir === 0) {
        if (rowOffset + VISIBLE < n) {
          rowOffset = Math.min(n - VISIBLE, rowOffset + VISIBLE);
          return pushScreen().concat([{ type: 'inputHandled' }]);
        }
        if (dayIndex + 1 < days.length) {
          dayIndex += 1;
          rowOffset = 0;
          return pushScreen().concat([{ type: 'inputHandled' }]);
        }
        return [{ type: 'inputHandled' }];
      }
      if (dir === 1) {
        if (rowOffset > 0) {
          rowOffset = Math.max(0, rowOffset - VISIBLE);
          return pushScreen().concat([{ type: 'inputHandled' }]);
        }
        if (dayIndex > 0) {
          dayIndex -= 1;
          var prev = currentDay();
          var pn = prev ? prev.items.length : 0;
          rowOffset = pn > VISIBLE ? pn - VISIBLE : 0;
          return pushScreen().concat([{ type: 'inputHandled' }]);
        }
        return [{ type: 'inputHandled' }];
      }
    }

    return [{ type: 'inputUnhandled' }];
  };
})(this);
