import { test } from 'node:test';
import assert from 'node:assert/strict';
import { downloadParams, extractOriginal } from '../docs/unepub.js';

const page = new URL('https://tuta-amb.github.io/cam.are.na/unepub.html');
const link = new URL(page);
link.searchParams.set('url', 'https://attachments.are.na/7/id.epub?123');
link.searchParams.set('range', '101-103');
link.hash = '#original%20in%20%E5%A4%A7%E9%98%AA.heic';
const params = downloadParams(link);

const bytes = Uint8Array.from([10, 20, 30]);
const rangeResponse = (headers, data = bytes) => new Response(data, { status: 206, headers });
const validRange = { 'Content-Range': 'bytes 101-103/240', 'Content-Length': '3' };

test('bare page, encoded original name, and blocked authorities', () => {
  assert.equal(downloadParams(page), null);
  assert.equal(params.name, 'original in 大阪.heic');
  assert.equal(params.start, 101);
  for (const bad of ['https://attachments.are.na@invalid.example/a.epub', 'https://attachments.are.na:3000/a.epub',
    'https://user@attachments.are.na/a.epub', 'http://attachments.are.na/a.epub', 'https://attachments.are.na/a.jpg']) {
    const unsafe = new URL(link); unsafe.searchParams.set('url', bad);
    assert.throws(() => downloadParams(unsafe));
  }
  const unsafe = new URL(link); unsafe.searchParams.set('range', '101-99999999');
  assert.throws(() => downloadParams(unsafe));
});

test('206 streams exactly the selected bytes and omits credentials', async () => {
  const updates = [];
  const result = await extractOriginal(params, async (url, args) => {
    assert.equal(url.href, 'https://attachments.are.na/7/id.epub?123');
    assert.equal(args.headers.Range, 'bytes=101-103');
    assert.equal(args.credentials, 'omit');
    assert.equal(args.redirect, 'error');
    return rangeResponse(validRange);
  }, (...args) => updates.push(args));
  assert.deepEqual(new Uint8Array(await result.arrayBuffer()), bytes);
  assert.deepEqual(updates, [[0, 3], [3, 3]]);
});

test('200 ignores the range and still returns only image bytes', async () => {
  const whole = new Uint8Array(240);
  whole.set(bytes, 101);
  const response = new Response(whole, { status: 200, headers: { 'Content-Length': '240' } });
  const result = await extractOriginal(params, async () => response);
  assert.deepEqual(new Uint8Array(await result.arrayBuffer()), bytes);
});

test('wrong or truncated partial response fails closed', async () => {
  for (const response of [rangeResponse({}), rangeResponse({ 'Content-Range': 'bytes 100-102/240' }),
    rangeResponse(validRange, bytes.subarray(0, 2)), rangeResponse(validRange, Uint8Array.from([10, 20, 30, 40])),
    new Response(new Uint8Array(103), { status: 200 })]) {
    await assert.rejects(extractOriginal(params, async () => response));
  }
});
