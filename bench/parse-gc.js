// 解析 -Xlog:gc* 文本日志：停顿次数、分布、堆变化
const fs = require('fs');
const path = require('path');

const dir = 'D:/lenovo/Documents/collab/bench';
const files = fs.readdirSync(dir).filter((f) => /^gc-.*\.log$/.test(f)).sort();

const pauseRe = /GC\(\d+\)\s+Pause\s+(\w+)([^)]*)\)?.*?(\d+)M->(\d+)M\((\d+)M\)\s+([\d.]+)ms/;

function pct(arr, p) {
  if (!arr.length) return 0;
  const s = [...arr].sort((a, b) => a - b);
  return s[Math.min(s.length - 1, Math.floor((p / 100) * s.length))];
}

const rows = [];
for (const f of files) {
  const text = fs.readFileSync(path.join(dir, f), 'utf8');
  const lines = text.split(/\r?\n/);
  const pauses = [];
  const heaps = [];
  let young = 0, full = 0, remark = 0, cleanup = 0;
  for (const line of lines) {
    const m = line.match(pauseRe);
    if (!m) continue;
    const kind = m[1];
    const ms = Number(m[6]);
    pauses.push(ms);
    heaps.push({ before: Number(m[3]), after: Number(m[4]), total: Number(m[5]) });
    if (kind === 'Young') young++;
    else if (kind === 'Full') full++;
    else if (kind === 'Remark') remark++;
    else if (kind === 'Cleanup') cleanup++;
  }
  const totalPause = pauses.reduce((a, b) => a + b, 0);
  const maxHeap = heaps.length ? Math.max(...heaps.map((h) => h.before)) : 0;
  const peakAfter = heaps.length ? Math.max(...heaps.map((h) => h.after)) : 0;
  rows.push({
    file: f,
    gc: pauses.length,
    young, full, remark, cleanup,
    totalPauseMs: Number(totalPause.toFixed(1)),
    avgMs: pauses.length ? Number((totalPause / pauses.length).toFixed(2)) : 0,
    p50: Number(pct(pauses, 50).toFixed(2)),
    p95: Number(pct(pauses, 95).toFixed(2)),
    maxMs: Number(Math.max(0, ...pauses).toFixed(2)),
    peakHeapBeforeMB: maxHeap,
    peakHeapAfterMB: peakAfter,
    heapMB: heaps.length ? heaps[0].total : 0,
  });
}

console.table(rows);
fs.writeFileSync(path.join(dir, 'gc-summary.json'), JSON.stringify(rows, null, 2));

// 汇总：所有日志合计
const totalGc = rows.reduce((a, r) => a + r.gc, 0);
const totalFull = rows.reduce((a, r) => a + r.full, 0);
const allMax = Math.max(0, ...rows.map((r) => r.maxMs));
console.log(`\n合计 GC 停顿 ${totalGc} 次，Full GC ${totalFull} 次，单次最大停顿 ${allMax} ms`);
