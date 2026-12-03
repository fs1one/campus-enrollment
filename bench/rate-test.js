// 限流验证：同一学生连续提交 N 次，看第几次开始 429
const BASES = (process.env.BASES || process.env.BASE || 'http://127.0.0.1:8080')
  .split(',').map((s) => s.trim()).filter(Boolean);
let baseCursor = 0;
const nextBase = () => BASES[baseCursor++ % BASES.length];
const STUDENT = process.env.STUDENT || '10001';
const SECTION = process.env.SECTION || '2502';
const TIMES = Number(process.env.TIMES || 40);

async function main() {
  const jar = {};
  const put = (res) => {
    const raw = res.headers.getSetCookie ? res.headers.getSetCookie() : [];
    for (const line of raw) {
      const [kv] = line.split(';');
      const i = kv.indexOf('=');
      jar[kv.slice(0, i)] = kv.slice(i + 1);
    }
  };
  const cookie = () => Object.entries(jar).map(([k, v]) => `${k}=${v}`).join('; ');

  let res = await fetch(`${nextBase()}/api/auth/csrf`, { headers: { cookie: cookie() } });
  put(res);
  let csrf = await res.json();

  const user = 'bench' + String(STUDENT - 10000).padStart(4, '0');
  res = await fetch(`${nextBase()}/api/auth/login`, {
    method: 'POST',
    headers: { 'content-type': 'application/x-www-form-urlencoded', [csrf.headerName]: csrf.token, cookie: cookie() },
    body: new URLSearchParams({ username: user, password: 'demo123' }),
    redirect: 'manual',
  });
  put(res);
  await res.text();
  res = await fetch(`${nextBase()}/api/auth/csrf`, { headers: { cookie: cookie() } });
  put(res);
  csrf = await res.json();

  let firstLimit = -1;
  const counts = {};
  for (let i = 1; i <= TIMES; i++) {
    res = await fetch(`${nextBase()}/api/students/${STUDENT}/enrollments/${SECTION}`, {
      method: 'PUT',
      headers: { [csrf.headerName]: csrf.token, 'Idempotency-Key': `rate-${STUDENT}-${i}`, cookie: cookie() },
    });
    const body = await res.text();
    counts[res.status] = (counts[res.status] || 0) + 1;
    if (res.status === 429 && firstLimit < 0) {
      firstLimit = i;
      console.log(`第 ${i} 次开始限流：`, body.slice(0, 200));
    }
  }
  console.log('状态分布:', JSON.stringify(counts));
  console.log(`首次 429 出现在第 ${firstLimit} 次`);
}

main().catch((e) => { console.error('ERR', e); process.exit(1); });
