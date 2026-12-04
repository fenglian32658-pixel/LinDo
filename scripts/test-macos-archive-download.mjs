import assert from 'node:assert/strict';
import {execFile} from 'node:child_process';
import {createServer} from 'node:http';
import {mkdir, mkdtemp, readFile, readdir, rm, writeFile} from 'node:fs/promises';
import {tmpdir} from 'node:os';
import {join} from 'node:path';
import test from 'node:test';
import {fileURLToPath} from 'node:url';
import {promisify} from 'node:util';

const run = promisify(execFile);

test('macOS downloads the authenticated archive without reopening Connect', {skip: process.platform !== 'darwin'}, async () => {
  const tmp = await mkdtemp(join(tmpdir(), 'lindo-archive-'));
  const downloads = join(tmp, 'Downloads');
  const chosen = join(tmp, 'Chosen folder');
  const filename = 'user_archive-fixture.zip';
  let server;
  try {
    await mkdir(downloads);
    await mkdir(chosen);
    await writeFile(join(chosen, 'replace.zip'), 'existing file');
    await writeFile(join(downloads, filename), 'existing file');
    await writeFile(join(tmp, 'example.csv'), 'id,example\n1,local\n');
    await run('/usr/bin/zip', ['-q', filename, 'example.csv'], {cwd: tmp});
    const zip = await readFile(join(tmp, filename));
    let transfers = 0;
    server = createServer((req, res) => {
      if (req.url === '/connect') {
        res.writeHead(200, {'Content-Type': 'text/html', 'Set-Cookie': 'archive_fixture=local; HttpOnly; Path=/'});
        res.end('<title>Connect fixture</title>');
      } else if (req.url === '/archive') {
        res.writeHead(302, {Location: '/file/123'});
        res.end();
      } else if (req.url === '/file/123' && req.headers.cookie?.includes('archive_fixture=local')) {
        transfers++;
        res.writeHead(200, {'Content-Type': 'application/zip', 'Content-Disposition': 'attachment; filename="' + filename + '"'});
        res.end(zip);
      } else if (req.url === '/interrupted' || req.url === '/slow') {
        res.writeHead(200, {'Content-Type': 'application/zip', 'Content-Disposition': 'attachment; filename="partial.zip"', 'Content-Length': zip.length});
        res.write(zip.subarray(0, 12));
        if (req.url === '/interrupted') setTimeout(() => res.destroy(), 300);
      } else if (req.url === '/expired') {
        res.writeHead(410, {'Content-Type': 'application/zip', 'Content-Disposition': 'attachment'});
        res.end();
      } else {
        res.writeHead(401, {'Content-Type': 'text/html'});
        res.end('<title>Sign in</title>');
      }
    });
    await new Promise(resolve => server.listen(0, '127.0.0.1', resolve));
    const source = fileURLToPath(new URL('./fixtures/macos-archive-download.m', import.meta.url));
    const binary = join(tmp, 'archive-test');
    await run('xcrun', ['clang', '-fobjc-arc', '-Wno-deprecated-declarations', source,
      '-framework', 'Cocoa', '-framework', 'WebKit', '-framework', 'Security', '-framework', 'Network', '-framework', 'CFNetwork', '-o', binary]);
    await run(binary, ['http://127.0.0.1:' + server.address().port, chosen], {timeout: 60000});
    assert.equal(transfers, 3);
    assert.deepEqual(await readdir(downloads), [filename]);
    assert.deepEqual((await readdir(chosen)).sort(), ['my archive.zip', 'replace.zip']);
    assert.deepEqual(await readFile(join(chosen, 'my archive.zip')), zip);
    assert.deepEqual(await readFile(join(chosen, 'replace.zip')), zip);
    assert.equal(await readFile(join(downloads, filename), 'utf8'), 'existing file');
  } finally {
    server?.closeAllConnections();
    server?.close();
    await rm(tmp, {recursive: true, force: true});
  }
});
