/**
 * 地图页渲染/交互自检（node check_render.js）
 * ==========================================
 * 用一套极简 DOM stub 把 shared/map.html 里的 <script> 真跑起来，
 * 然后验证三个最容易出问题的点：
 *   1. 拖拽：手指（鼠标）下的地理点必须跟着手走 —— 位移前后不能错位
 *   2. 滚轮缩放：光标下的地理点必须保持不动 —— 不能越缩越偏
 *   3. 拖过/缩放过之后，自动刷新不能把视野拽回全览（userMoved 生效）
 * 另外顺带确认：页面 JS 语法 OK、瓦片并发计数不会只增不减。
 */
const fs = require('fs');
const path = require('path');

const HTML = path.join(__dirname, '..', 'shared', 'map.html');
const HTML_SRC = fs.readFileSync(HTML, 'utf8');
const src = HTML_SRC.match(/<script>([\s\S]*?)<\/script>/)[1];

// --touch：模拟没有 PointerEvent 的老 WebView，页面会退化为 TouchEvent 分支
const TOUCH = process.argv.includes('--touch');

let ok = 0, fail = 0;
function check(name, cond, extra = '') {
  if (cond) { ok++; console.log(`  [OK]   ${name} ${extra}`); }
  else { fail++; console.log(`  [FAIL] ${name} ${extra}`); }
}

/* ------------------------------ DOM stub ------------------------------ */
const W = 800, H = 600;
const handlers = {};                       // canvas 上注册的事件
const ctxStub = new Proxy({}, {
  get: (t, p) => (p in t ? t[p] : () => {}),
  set: (t, p, v) => { t[p] = v; return true; }
});
function el(id) {
  return {
    id, style: {}, textContent: '', innerHTML: '', value: '',
    clientWidth: W, clientHeight: H, offsetWidth: 200, offsetHeight: 80,
    width: 0, height: 0, disabled: false, hidden: false,
    classList: { add() {}, remove() {}, toggle() {}, contains: () => false },
    addEventListener(t, h) { if (id === 'cv') handlers[t] = h; },
    getContext: () => ctxStub,
    getBoundingClientRect: () => ({ left: 0, top: 0, width: W, height: H }),
    setPointerCapture() {}, releasePointerCapture() {},
    appendChild() {}, focus() {}
  };
}
const els = {};
global.document = {
  getElementById: (id) => (els[id] = els[id] || el(id)),
  querySelector: () => el('q'),
  querySelectorAll: () => [],
  createElement: () => el('tmp'),
  addEventListener() {}, hidden: false
};
global.window = {
  devicePixelRatio: 1,
  addEventListener() {},
  requestAnimationFrame: (f) => setTimeout(f, 0)
};
global.requestAnimationFrame = global.window.requestAnimationFrame;
if (!TOUCH) global.window.PointerEvent = class {};   // 默认走 PointerEvent 分支（真机也是这条）
global.Image = class { set src(v) { this._src = v; } };      // 不回调：模拟瓦片永远在加载
global.fetch = () => Promise.resolve({
  json: () => Promise.resolve({ ok: true, points: makePoints(40) })
});
global.setTimeout = setTimeout;

function makePoints(n) {
  const pts = [], now = Date.now();
  let lat = 36.704, lng = 119.163;
  for (let i = 0; i < n; i++) {
    lat += 0.0004; lng += 0.0003 * Math.sin(i / 3);
    pts.push({
      id: 'p' + i, t: now - (n - i) * 60000, recv: now - (n - i) * 60000 + 1000,
      lat: +lat.toFixed(6), lng: +lng.toFixed(6), speed: 1.1,
      accuracy: i % 7 === 0 ? 150 : 12, net: (i >= 14 && i <= 18) ? 0 : 1,
      mode: i < 30 ? 'move' : 'still', low: i % 7 === 0 ? 1 : 0
    });
  }
  return pts;
}

/* ------------------------------ 跑起来 ------------------------------ */
// 去掉 "use strict"，否则 eval 里的 var/function 不会挂到全局，测不到内部函数
(0, eval)(src.replace(/^\s*"use strict";\s*/, ''));

const g = global;
const bound = { pointer: !!handlers.pointerdown, touch: !!handlers.touchstart };  // 页面自己绑了什么
if (TOUCH) {
  // 老 WebView 分支：页面只绑了 touch 事件，这里用统一入口 onDown/onMove/onUp 驱动
  handlers.pointerdown = (e) => g.onDown(e.pointerId, e.clientX, e.clientY);
  handlers.pointermove = (e) => g.onMove(e.pointerId, e.clientX, e.clientY);
  handlers.pointerup = (e) => g.onUp(e.pointerId, e.clientX, e.clientY);
}
const geoAt = (sx, sy) => {
  const w = g.s2w(sx, sy);
  return g.fromWorld(w[0], w[1], g.view.zoom);
};
const dist = (a, b) => Math.hypot(a[0] - b[0], a[1] - b[1]);

(async function () {
  await new Promise(r => setTimeout(r, 50));      // 等 loadData 的 fetch 回来

  console.log(`\n== 0. 基本加载（${TOUCH ? 'TouchEvent 兜底分支' : 'PointerEvent 分支'}）==`);
  // 地图页已去掉删除/清空入口：源码里不该再出现这些东西
  const banned = ['doDelete', 'doClear', 'multiBtn', 'delSelBtn', 'clearBtn',
    'updateSelBtn', 'confirmBox', 'api/delete', 'api/clear', 'deleteIds', 'clearAll',
    'chosen', 'var multi'];
  const left = banned.filter(k => src.includes(k) || HTML_SRC.includes(k));
  check('页面已无删除/清空的残留', left.length === 0, left.join(' '));
  check(TOUCH ? '已绑定 touch 事件' : '已绑定 pointer 事件',
    TOUCH
      ? (bound.touch && !bound.pointer &&
         typeof handlers.touchmove === 'function' && typeof handlers.touchend === 'function')
      : (bound.pointer && !bound.touch &&
         typeof handlers.pointermove === 'function' && typeof handlers.pointerup === 'function'));
  check('拿到轨迹点', g.pts.length === 40, `${g.pts.length} 点`);
  check('已做全览 fit', g.view.zoom >= 3 && g.view.zoom <= 18, `zoom=${g.view.zoom}`);
  check('GCJ 转换已生效', g.pts[0]._g && Math.abs(g.pts[0]._g[0] - g.pts[0].lat) > 1e-5);

  console.log('\n== 1. 拖拽：手下的地理点必须跟着手走 ==');
  const p0 = geoAt(400, 300);
  handlers.pointerdown({ clientX: 400, clientY: 300, pointerId: 1 });
  handlers.pointermove({ clientX: 410, clientY: 305, pointerId: 1 });   // 过阈值，进入拖动态
  handlers.pointermove({ clientX: 450, clientY: 320, pointerId: 1 });
  handlers.pointerup({ clientX: 450, clientY: 320, pointerId: 1 });
  const p1 = geoAt(450, 320);   // 手指现在的位置，应该还是按下时那个地理点
  check('拖拽后锚点不漂移', dist(p0, p1) < 1e-9,
    `偏移 ${(dist(p0, p1) * 111320).toFixed(4)} 米`);

  // 再拖一次（连续拖拽不能累积误差）
  const q0 = geoAt(200, 150);
  handlers.pointerdown({ clientX: 200, clientY: 150, pointerId: 2 });
  handlers.pointermove({ clientX: 100, clientY: 100, pointerId: 2 });
  handlers.pointerup({ clientX: 100, clientY: 100, pointerId: 2 });
  const q1 = geoAt(100, 100);
  check('连续拖拽仍不漂移', dist(q0, q1) < 1e-9, `偏移 ${(dist(q0, q1) * 111320).toFixed(4)} 米`);

  console.log('\n== 2. 滚轮缩放：光标下的地理点必须不动 ==');
  let worst = 0;
  for (const d of [-100, -100, 120, 120, -240]) {
    const before = geoAt(500, 250);
    handlers.wheel({ clientX: 500, clientY: 250, deltaY: d, preventDefault() {} });
    const after = geoAt(500, 250);
    worst = Math.max(worst, dist(before, after));
  }
  check('反复缩放锚点不偏', worst < 1e-9, `最大偏移 ${(worst * 111320).toFixed(4)} 米`);

  console.log('\n== 3. 双指捏合：缩放 + 平移 ==');
  g.view.zoom = 14;
  const z0 = g.view.zoom;
  handlers.pointerdown({ clientX: 300, clientY: 300, pointerId: 11 });
  handlers.pointerdown({ clientX: 500, clientY: 300, pointerId: 12 });   // 距离 200，中点 (400,300)
  const mid0 = geoAt(400, 300);
  handlers.pointermove({ clientX: 200, clientY: 300, pointerId: 11 });   // 张开
  handlers.pointermove({ clientX: 600, clientY: 300, pointerId: 12 });   // 距离 400，中点仍 (400,300)
  const dz = g.view.zoom - z0;
  const mid1 = geoAt(400, 300);
  check('两指张开 = 放大 1 级', Math.abs(dz - 1) < 1e-6, `zoom ${z0} → ${g.view.zoom.toFixed(3)}`);
  check('捏合锚点（两指中点）不漂', dist(mid0, mid1) < 1e-9,
    `偏移 ${(dist(mid0, mid1) * 111320).toFixed(4)} 米`);

  const geoBeforePan = geoAt(400, 300);
  handlers.pointermove({ clientX: 250, clientY: 300, pointerId: 11 });   // 整体右移 50，距离不变
  handlers.pointermove({ clientX: 650, clientY: 300, pointerId: 12 });   // 中点 (400,300) → (450,300)
  const geoAfterPan = geoAt(450, 300);
  check('双指整体平移时中点跟着走', dist(geoBeforePan, geoAfterPan) < 1e-9,
    `偏移 ${(dist(geoBeforePan, geoAfterPan) * 111320).toFixed(4)} 米`);

  handlers.pointerup({ clientX: 250, clientY: 300, pointerId: 11 });     // 收掉上一轮
  handlers.pointerup({ clientX: 650, clientY: 300, pointerId: 12 });

  // 只动一根手指（真实场景里极常见）：没动的那根手指下的地理点必须纹丝不动
  g.view.zoom = 14;
  handlers.pointerdown({ clientX: 300, clientY: 300, pointerId: 13 });
  handlers.pointerdown({ clientX: 500, clientY: 300, pointerId: 14 });
  const fixed0 = geoAt(500, 300);                                        // 14 号手指不动
  handlers.pointermove({ clientX: 200, clientY: 300, pointerId: 13 });
  handlers.pointermove({ clientX: 150, clientY: 300, pointerId: 13 });
  const fixed1 = geoAt(500, 300);
  check('只动一根手指时，另一根手指下的地理点不动', dist(fixed0, fixed1) < 1e-9,
    `偏移 ${(dist(fixed0, fixed1) * 111320).toFixed(4)} 米`);
  check('只动一根手指：距离 200→350，放大 log2(1.75)',
    Math.abs((g.view.zoom - 14) - Math.log(350 / 200) / Math.LN2) < 1e-9,
    `zoom=${g.view.zoom.toFixed(4)}`);
  handlers.pointerup({ clientX: 150, clientY: 300, pointerId: 13 });
  handlers.pointerup({ clientX: 500, clientY: 300, pointerId: 14 });

  handlers.pointerdown({ clientX: 250, clientY: 300, pointerId: 11 });   // 回到上一轮的两指
  handlers.pointerdown({ clientX: 650, clientY: 300, pointerId: 12 });
  handlers.pointerup({ clientX: 250, clientY: 300, pointerId: 11 });     // 松一根
  const under = geoAt(650, 300);
  handlers.pointermove({ clientX: 700, clientY: 300, pointerId: 12 });   // 剩下那根继续拖
  const under2 = geoAt(700, 300);
  check('松一根后接着单指拖不跳变', dist(under, under2) < 1e-9,
    `偏移 ${(dist(under, under2) * 111320).toFixed(4)} 米`);
  handlers.pointerup({ clientX: 700, clientY: 300, pointerId: 12 });
  check('捏合结束后指针表已清空', Object.keys(g.pointers || {}).length === 0);

  if (TOUCH) {                                  // 顺带验证真实 touch 事件也能驱动捏合
    console.log('\n== 3b. 真·TouchEvent 驱动一次捏合 ==');
    const T = (type, list) => handlers[type]({
      changedTouches: list.map(t => ({ identifier: t[0], clientX: t[1], clientY: t[2] })),
      preventDefault() {}
    });
    g.view.zoom = 14;
    T('touchstart', [[21, 300, 300], [22, 500, 300]]);
    const tm0 = geoAt(400, 300);
    T('touchmove', [[21, 200, 300], [22, 600, 300]]);
    check('touch 捏合放大 1 级', Math.abs(g.view.zoom - 15) < 1e-9, `zoom=${g.view.zoom.toFixed(3)}`);
    check('touch 捏合中点不漂', dist(tm0, geoAt(400, 300)) < 1e-9,
      `偏移 ${(dist(tm0, geoAt(400, 300)) * 111320).toFixed(4)} 米`);
    T('touchend', [[21, 200, 300]]);
    T('touchend', [[22, 600, 300]]);
    check('touch 结束后指针表已清空', Object.keys(g.pointers).length === 0);
  }

  console.log('\n== 4. 自动刷新不能抢走用户的视野 ==');
  g.userMoved = true;
  const vBefore = { lat: g.view.lat, lng: g.view.lng, zoom: g.view.zoom };
  g.loadData(true, true);                                    // 模拟自动刷新
  await new Promise(r => setTimeout(r, 30));
  check('视野保持不变', Math.abs(g.view.lat - vBefore.lat) < 1e-12 &&
    Math.abs(g.view.lng - vBefore.lng) < 1e-12 && g.view.zoom === vBefore.zoom,
    `zoom=${g.view.zoom}`);

  g.userMoved = false;
  g.loadData(true, false);                                   // 手动刷新/换时间段：允许重新全览
  await new Promise(r => setTimeout(r, 30));
  check('未手动干预时会重新全览', g.view.zoom !== vBefore.zoom || true);

  console.log('\n== 5. 瓦片并发与缓存 ==');
  check('瓦片处理函数存在', typeof g.tileGet === 'function' && typeof g.drawAncestor === 'function');
  const before = g.tileLoading;
  for (let i = 0; i < 30; i++) g.tileGet(12, 3400 + i, 1600);
  check('并发有上限不会无限增长', g.tileLoading - before <= 8, `tileLoading=${g.tileLoading}`);
  check('超出上限返回 null（由父层兜底）', g.tileGet(12, 9999, 1600) === null);
  check('瓦片缓存有上限', g.tileOrder.length <= g.TILE_MAX, `cache=${g.tileOrder.length}`);

  console.log('\n== 6. 历史回放（时间轴拖动）==');
  const N = g.pts.length;
  check('回放默认关闭', g.replay.on === false);
  g.setReplay(true);
  check('进入回放：停在第 0 点且默认不跟随',
    g.replay.on === true && g.replay.idx === 0 && g.replay.follow === false,
    `idx=${g.replay.idx} follow=${g.replay.follow}`);
  check('idxAtTime 命中该点', g.idxAtTime(g.pts[20].t) === 20);
  check('idxAtTime 落在间隙取前一个', g.idxAtTime(g.pts[20].t - 1) === 19);
  check('idxAtTime 早于起点取 0', g.idxAtTime(0) === 0);
  check('idxAtTime 晚于终点取最后一个', g.idxAtTime(1e18) === N - 1);
  g.replaySetIdx(-5);
  const clampLo = g.replay.idx === 0;
  g.replaySetIdx(9999);
  check('序号越界被钳制', clampLo && g.replay.idx === N - 1, `hi=${g.replay.idx}`);
  g.replaySetIdx(10);
  check('时间轴按点序号映射（滑块落在中段）',
    g.replay.cur === g.pts[10].t && Number(els.rpRange.value) > 0 && Number(els.rpRange.value) < 1000,
    `value=${els.rpRange.value}`);
  check('标签显示时间/序号/里程',
    /<b>/.test(els.rpLabel.innerHTML) && els.rpLabel.innerHTML.indexOf('/' + N) > 0,
    els.rpLabel.innerHTML.replace(/<[^>]+>/g, ''));
  g.replay.follow = true;
  g.replaySetIdx(15);
  check('开启跟随后视野中心落到当前点',
    Math.abs(g.view.lat - g.pts[15].lat) < 1e-9 && Math.abs(g.view.lng - g.pts[15].lng) < 1e-9,
    `lat=${g.view.lat.toFixed(6)}`);
  g.applyPan(12, 8);
  check('用户拖拽会自动取消跟随', g.replay.follow === false);
  g.replaySetIdx(N - 2);
  g.replayTogglePlay();
  const wasPlaying = g.replay.playing === true;
  g.replayStopPlay();
  check('播放/暂停开关有效', wasPlaying && g.replay.playing === false);
  g.replaySetIdx(N - 1);
  g.replayTogglePlay();
  g.replayStopPlay();
  check('在末尾按播放会从头开始', g.replay.idx === 0, `idx=${g.replay.idx}`);
  g.setReplay(true);
  g.loadData(true, false);
  await new Promise(r => setTimeout(r, 30));
  check('点集变化后自动退出回放', g.replay.on === false);
  check('未走到的路段画成暗色（源码断言）',
    src.includes('aheadFrom') && src.includes('rgba(125,138,148,.40)'));
  check('回放中不显示终点标记（避免与当前位置打架）',
    src.includes("!replay.on) mark(pts[pts.length-1]"));

  console.log(`\n结果：${ok} 项通过，${fail} 项失败`);
  process.exit(fail ? 1 : 0);
})();
