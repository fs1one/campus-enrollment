// 选课受理压测：并发登录取 session → 洪峰提交 → 统计延迟与结果
// 用法: CONCURRENCY=100 STUDENTS=1000 node bench.js
const BASE = process.env.BASE || 'http://127.0.0.1:8080';
const CONCURRENCY = Number(process.env.CONCURRENCY || 100);
const STUDENTS = Number(process.env.STUDENTS || 1000);
const SECTION = Number(process.env.SECTION || 999);
const SECTIONS = (process.env.SECTIONS || String(SECTION)).split(',').map((s) => Number(s.trim())).filter(Boolean);
/** >0 时进入稳态模式：固定并发持续压测 DURATION 秒，而不是打完一批就停。 */
const DURATION = Number(process.env.DURATION || 0);
const STUDENT_BASE = Number(process.env.STUDENT_BASE || 10001);
const TAG = process.env.TAG || 'run';

class Jar {
  constructor() { this.c = {}; }
  put(res) {
    const raw = res.headers.getSetCookie ? res.headers.getSetCookie() : [];
    for (const line of raw) {
      const [kv] = line.split(';');
      const i = kv.indexOf('=');
      this.c[kv.slice(0, i)] = kv.slice(i + 1);
    }
  }
  header() { return Object.entries(this.c).map(([k, v]) => `${k}=${v}`).join('; '); }
}

async function login(studentId) {
  const jar = new Jar();
  let res = await fetch(`${BASE}/api/auth/csrf`, { headers: { cookie: jar.header() } });
  jar.put(res);
  const csrf1 = await res.json();
  const username = 'bench' + String(studentId - 10000).padStart(4, '0');
  res = await fetch(`${BASE}/api/auth/login`, {
    method: 'POST',
    headers: { 'content-type': 'application/x-www-form-urlencoded', [csrf1.headerName]: csrf1.token, cookie: jar.header() },
    body: new URLSearchParams({ username, password: 'demo123' }),
    redirect: 'manual',
  });
  jar.put(res);
  if (res.status !== 200) return null;
  await res.text();
  res = await fetch(`${BASE}/api/auth/csrf`, { headers: { cookie: jar.header() } });
  jar.put(res);
  const csrf2 = await res.json();
  return { jar, csrf: csrf2, studentId, username };
}

async function enroll(sess, seq, sectionOverride) {
  const sectionId = sectionOverride || SECTIONS[(sess.studentId - STUDENT_BASE) % SECTIONS.length];
  const t0 = performance.now();
  let status = 0, error = null;
  try {
    const res = await fetch(`${BASE}/api/students/${sess.studentId}/enrollments/${sectionId}`, {
      method: 'PUT',
      headers: { [sess.csrf.headerName]: sess.csrf.token, 'Idempotency-Key': `${TAG}-${sess.studentId}-${seq}`, cookie: sess.jar.header() },
    });
    status = res.status;
    await res.text();
  } catch (e) { error = e.message; }
  return { ms: performance.now() - t0, status, error };
}

function pct(sorted, p) {
  if (!sorted.length) return 0;
  const i = Math.min(sorted.length - 1, Math.floor((p / 100) * sorted.length));
  return sorted[i];
}

async function main() {
  console.log(`[bench] concurrency=${CONCURRENCY} students=${STUDENTS} section=${SECTION} tag=${TAG}`);
  const t0 = performance.now();
  const sessions = [];
  const loginErrors = [];
  let idx = 0;
  async function loginWorker() {
    while (true) {
      const i = idx++;
      if (i >= STUDENTS) return;
      try {
        const s = await login(STUDENT_BASE + i);
        if (s) sessions.push(s); else loginErrors.push(STUDENT_BASE + i);
      } catch (e) { loginErrors.push(STUDENT_BASE + i); }
    }
  }
  await Promise.all(Array.from({ length: Math.min(Math.max(CONCURRENCY, 20), 100) }, loginWorker));
  const tLogin = performance.now() - t0;
  console.log(`[bench] 登录完成 ${sessions.length}/${STUDENTS}，失败 ${loginErrors.length}，用时 ${(tLogin / 1000).toFixed(1)}s`);

  const lat = [];
  const statusCount = {};
  let cursor = 0;
  const t1 = performance.now();
  async function loadWorker(w) {
    if (DURATION > 0) {
      // 稳态模式：学生池轮转 + 教学班轮转，持续打满 DURATION 秒
      const deadline = t1 + DURATION * 1000;
      while (performance.now() < deadline) {
        const i = cursor++ % sessions.length;
        const r = await enroll(sessions[i], w, SECTIONS[cursor % SECTIONS.length]);
        lat.push(r.ms);
        const key = r.error ? 'ERR' : String(r.status);
        statusCount[key] = (statusCount[key] || 0) + 1;
      }
      return;
    }
    while (true) {
      const i = cursor++;
      if (i >= sessions.length) return;
      const r = await enroll(sessions[i], w);
      lat.push(r.ms);
      const key = r.error ? 'ERR' : String(r.status);
      statusCount[key] = (statusCount[key] || 0) + 1;
    }
  }
  await Promise.all(Array.from({ length: CONCURRENCY }, (_, w) => loadWorker(w)));
  const elapsed = performance.now() - t1;

  lat.sort((a, b) => a - b);
  const total = lat.length;
  const sum = lat.reduce((a, b) => a + b, 0);
  const result = {
    tag: TAG,
    concurrency: CONCURRENCY,
    students: sessions.length,
    durationSec: DURATION || null,
    requests: total,
    ok: statusCount['200'] || 0,
    accepted: statusCount['202'] || 0,
    conflict: statusCount['409'] || 0,
    unavailable: statusCount['503'] || 0,
    errors: statusCount['ERR'] || 0,
    other: Object.fromEntries(Object.entries(statusCount).filter(([k]) => !['200', '202', '409', '503', 'ERR'].includes(k))),
    qps: elapsed > 0 ? Number((total / (elapsed / 1000)).toFixed(1)) : 0,
    avgMs: total ? Number((sum / total).toFixed(1)) : 0,
    p50: Number(pct(lat, 50).toFixed(1)),
    p95: Number(pct(lat, 95).toFixed(1)),
    p99: Number(pct(lat, 99).toFixed(1)),
    maxMs: lat.length ? Number(lat[lat.length - 1].toFixed(1)) : 0,
    elapsedSec: Number((elapsed / 1000).toFixed(2)),
  };
  console.log(JSON.stringify(result, null, 2));
  require('fs').writeFileSync(`D:/lenovo/Documents/collab/bench/result-${TAG}.json`, JSON.stringify(result, null, 2));
}

main().catch((e) => { console.error('BENCH_ERR', e); process.exit(1); });
