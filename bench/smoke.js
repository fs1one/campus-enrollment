// 单次冒烟：登录 + 提交一次选课，确认接口契约
const BASE = process.env.BASE || 'http://127.0.0.1:8080';

function parseCookies(res) {
  const raw = res.headers.getSetCookie ? res.headers.getSetCookie() : [];
  return raw.map((c) => c.split(';')[0]).join('; ');
}

async function main() {
  const jar = {};
  const putCookie = (res) => {
    const raw = res.headers.getSetCookie ? res.headers.getSetCookie() : [];
    for (const c of raw) {
      const [kv] = c.split(';');
      const i = kv.indexOf('=');
      jar[kv.slice(0, i)] = kv.slice(i + 1);
    }
  };
  const cookieHeader = () => Object.entries(jar).map(([k, v]) => `${k}=${v}`).join('; ');

  // 1. csrf
  let res = await fetch(`${BASE}/api/auth/csrf`, { headers: { cookie: cookieHeader() } });
  putCookie(res);
  const csrf = await res.json();
  console.log('csrf:', csrf.headerName, csrf.token.slice(0, 8) + '...');

  // 2. login
  const body = new URLSearchParams({ username: 'bench0001', password: 'demo123' });
  res = await fetch(`${BASE}/api/auth/login`, {
    method: 'POST',
    headers: {
      'content-type': 'application/x-www-form-urlencoded',
      [csrf.headerName]: csrf.token,
      cookie: cookieHeader(),
    },
    body,
    redirect: 'manual',
  });
  putCookie(res);
  console.log('login:', res.status, (await res.text()).slice(0, 120));

  // 登录后 session 轮换（防会话固定），CSRF token 需重新获取
  res = await fetch(`${BASE}/api/auth/csrf`, { headers: { cookie: cookieHeader() } });
  putCookie(res);
  const csrf2 = await res.json();
  console.log('csrf2:', csrf2.token.slice(0, 8) + '...');

  // 3. enroll
  const key = `smoke-${Date.now()}`;
  res = await fetch(`${BASE}/api/students/10001/enrollments/999`, {
    method: 'PUT',
    headers: {
      [csrf2.headerName]: csrf2.token,
      'Idempotency-Key': key,
      cookie: cookieHeader(),
    },
  });
  console.log('enroll:', res.status, (await res.text()).slice(0, 300));
}

main().catch((e) => {
  console.error('ERR', e);
  process.exit(1);
});
