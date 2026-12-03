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

async function check(me, forum, home = response(200, 'text/html', 'fixture')) {
  const calls = [];
  const ctx = {
    location:{origin:'https://linux.do'}, document:{}, AbortSignal,
    fetch:async path => { calls.push(path); return calls.length === 1 ? me : home; },
    DOMParser: class {parseFromString() { return forum; }}
  };
  return {expired:await vm.runInNewContext('('+probe+')('+inspector+')',ctx), calls};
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
