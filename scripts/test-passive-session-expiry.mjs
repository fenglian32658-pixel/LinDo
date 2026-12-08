import {readFileSync} from 'node:fs';
import vm from 'node:vm';
import test from 'node:test';
import assert from 'node:assert/strict';

const read = path => readFileSync(new URL(path, import.meta.url), 'utf8');
const probe = read('../desktop-tauri/src-tauri/src/confirm-session-expiry.js');
const inspector = read('../composeApp/src/androidMain/assets/visible-forum-page.js');
const response = (status, type, body, blocked = false) => ({
  status, headers: {get: key => key === 'content-type' ? type : (blocked ? 'challenge' : null)},
  json: async () => JSON.parse(body), text: async () => body
});
const missing = response(404, 'application/json', '{"errors":["missing"]}');
const page = (data, blocker = false) => ({
  querySelector: s => s.startsWith('#challenge') && blocker ? {} : null,
  getElementById: () => data && ({textContent: JSON.stringify(data)})
});

async function check(me, forum, home = response(200, 'text/html', 'fixture'), visiblePage = false) {
  const calls = [];
  const ctx = {
    location:{origin:'https://linux.do'}, document:visiblePage ? forum : {}, AbortSignal, visiblePage,
    fetch:async path => { calls.push(path); return calls.length === 1 ? me : home; },
    DOMParser: class {parseFromString() { return forum; }}
  };
  return {expired:await vm.runInNewContext('('+probe+')('+inspector+',visiblePage)',ctx), calls};
}

test('two independent guest observations are required to expire the session', async () => {
  for (const me of [missing, response(200,'application/json','{"current_user":null}')]) {
    assert.deepEqual(await check(me,page({site:{}})), {expired:true,calls:['/session/current.json','/']});
  }
  for (const doc of [page({currentUser:{id:7,username:'reader'},site:{}}),page({site:{}},true),page(),page({})]) {
    assert.equal((await check(missing,doc)).expired,false);
  }
  assert.equal((await check(missing, page({site:{}}),response(403,'text/html','blocked',true))).expired,false);
});
test('ambiguous or blocked session responses retain the account without a second request', async () => {
  for (const me of [response(200,'application/json','{}'),response(200,'application/json','{broken'),
    response(200,'application/json','{"current_user":{"id":7}}'),response(404,'text/html','not found'),
    response(403,'application/json','{}',true),response(429,'application/json','{}'),response(500,'application/json','{}')]) {
    assert.deepEqual(await check(me,page({site:{}})),{expired:false,calls:['/session/current.json']});
  }
});

test('a visible guest topic and an empty session 404 confirm expiry without fetching the homepage', async () => {
  const guest = page({siteSettings:{}});
  const empty404 = response(404, 'text/plain; charset=utf-8', '');
  assert.deepEqual(await check(empty404, guest, undefined, true), {
    expired:true, calls:['/session/current.json']
  });
  for (const doc of [page({currentUser:{id:7, username:'reader'},site:{}}),page({site:{}},true),page(),page({})]) {
    assert.equal((await check(empty404, doc, undefined, true)).expired, false);
  }
  for (const me of [response(429,'text/html','Just a moment...',true), response(404,'text/html',''),
    response(200,'application/json','{"current_user":{"id":7,"username":"reader"}}')]) {
    assert.equal((await check(me, guest, undefined, true)).expired, false);
  }
});

test('the desktop window reports explicit guest evidence independently from the connection status', () => {
  const bridge = read('../desktop-tauri/src-tauri/src/bridge.rs');
  const windowProbe = bridge.match(/DESKTOP_VERIFY_PAGE_PROBE_JS: &str = r#"([^]*?)"#;/)[1];
  const inspect = (doc, authorized) => vm.runInNewContext(
    '(' + windowProbe + ')(document, ' + (authorized ? inspector : 'null') + ')',
    {location:{origin:'https://linux.do'}, document:doc}
  );
  const guest = page({siteSettings:{}});
  assert.equal(inspect(guest, true).guest, true);
  assert.equal(inspect(guest, false).guest, false);
  assert.equal(inspect(page({site:{},currentUser:{id:3,username:'reader'}}), true).guest, false);
  assert.equal(inspect(page(), true).guest, false);
  const challenge = inspect(page({site:{}}, true), true);
  assert.equal(challenge.challenge, true);
  assert.notEqual(challenge.guest, true);
});
