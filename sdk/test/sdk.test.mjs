import assert from 'node:assert/strict';
import { createHmac } from 'node:crypto';
import { beforeEach, test } from 'node:test';
import { applyVariant, chooseVariant, createClient, createStore, formatPrice, imageSrcSet, imageUrl, StuvGraphError, trackConversion, verifyWebhook } from '../dist/index.js';

const reply = (status, body) => new Response(JSON.stringify(body), { status, headers: { 'Content-Type': 'application/json' } });
function fake(...replies) {
    const calls = [];
    const fetch = async (url, init) => { calls.push({ url: new URL(url), headers: init.headers, init }); return replies.shift(); };
    return { calls, fetch };
}

test('public reads need no key and put the language in the address', async () => {
    const { calls, fetch } = fake(reply(200, { data: { id: '1' } }));
    await createClient({ projectId: 'p1', baseUrl: 'https://api.test/v2/', locale: 'es', fetch }).get('post', 'hola mundo', { fetchOptions: { next: { revalidate: 60 } } });
    assert.equal(calls[0].url.href, 'https://api.test/v2/public/content/p1/post/hola%20mundo?locale=es');
    assert.equal(calls[0].headers.get('authorization'), null);
    assert.deepEqual(calls[0].init.next, { revalidate: 60 });
});

test('with a key only published entries are listed, and a preview is never cached', async () => {
    const { calls, fetch } = fake(reply(200, { data: [], meta: {} }), reply(200, { data: {} }));
    const client = createClient({ apiKey: 'cms_test_x', baseUrl: 'https://api.test/v2', fetch });
    await client.list('post', { pageSize: 5, locale: 'en' });
    assert.equal(calls[0].url.searchParams.get('filter[status]'), 'PUBLISHED');
    assert.equal(calls[0].url.searchParams.get('page[size]'), '5');
    assert.equal(calls[0].headers.get('x-locale'), 'en');
    await client.get('post', 'x', { previewToken: 't', fetchOptions: { cache: 'force-cache' } });
    assert.equal(calls[1].headers.get('x-preview-token'), 't');
    assert.equal(calls[1].init.cache, 'no-store');
    await assert.rejects(createClient({ projectId: 'p', fetch }).get('post', 'x', { previewToken: 't' }), TypeError);
});

test('a missing entry is null and other failures say what happened', async () => {
    const { fetch } = fake(reply(404, { code: 'not_found', message: 'entry' }), reply(429, { code: 'quota_exceeded', message: 'slow down', errors: null }));
    const client = createClient({ projectId: 'p', fetch });
    assert.equal(await client.get('post', 'x'), null);
    await assert.rejects(client.list('post'), (e) => e instanceof StuvGraphError && e.status === 429 && e.code === 'quota_exceeded');
});

test('all walks every page', async () => {
    const page = (n) => reply(200, { data: [{ id: String(n) }], meta: { page: { currentPage: n, lastPage: 2 } } });
    const { calls, fetch } = fake(page(1), page(2));
    const ids = [];
    for await (const e of createClient({ projectId: 'p', fetch }).all('post')) ids.push(e.id);
    assert.deepEqual(ids, ['1', '2']);
    assert.equal(calls[1].url.searchParams.get('page[number]'), '2');
});

test('image addresses keep their parameters and other hosts are left alone', () => {
    const src = 'https://cms.test/v2/public/media/1/a.jpg';
    assert.equal(imageUrl(src, { width: 640, ratio: '16:9' }), `${src}?w=640&ar=16%3A9&fm=auto`);
    assert.equal(imageUrl('https://other.test/a.jpg', { width: 640 }), 'https://other.test/a.jpg');
    assert.equal(imageSrcSet(src, { widths: [384, 640] }), `${src}?w=384&fm=auto 384w, ${src}?w=640&fm=auto 640w`);
    assert.equal(imageSrcSet('/local.png'), undefined);
});

const experiment = { id: 'e1', goal: { type: 'EVENT', value: 'buy' }, variants: [{ key: 'original', weight: 1, values: {} }, { key: 'b', weight: 1, values: { title: 'B' } }] };
beforeEach(() => {
    const store = new Map();
    globalThis.window = {};
    globalThis.localStorage = { getItem: (k) => store.get(k) ?? null, setItem: (k, v) => store.set(k, v) };
});

test('a visitor keeps the same variant before and after the script loads', () => {
    const first = chooseVariant(experiment);
    for (let i = 0; i < 20; i++) assert.equal(chooseVariant(experiment).key, first.key);
    trackConversion('buy');
    assert.deepEqual(window.stuvgraph.q.at(-1), ['conversion', 'buy']);
    assert.equal(window.stuvgraph.q[0][0], 'exposure');
    window.stuvgraph = { variant: () => experiment.variants[1], q: [] };
    assert.equal(chooseVariant(experiment).key, 'b');
    assert.deepEqual(applyVariant({ title: 'A', body: 'x' }, experiment.variants[1]), { title: 'B', body: 'x' });
});

test('webhooks are checked for signature and age', async () => {
    const sign = (t, body) => `t=${t},v1=${createHmac('sha256', 'secret').update(`${t}.${body}`).digest('hex')}`;
    const now = Math.floor(Date.now() / 1000);
    assert.equal(await verifyWebhook('{}', sign(now, '{}'), 'secret'), true);
    assert.equal(await verifyWebhook('{"a":1}', sign(now, '{}'), 'secret'), false);
    assert.equal(await verifyWebhook('{}', sign(now - 1000, '{}'), 'secret'), false);
    assert.equal(await verifyWebhook('{}', null, 'secret'), false);
});

test('products are read from the store in batches, with the public key', async () => {
    const { calls, fetch } = fake(reply(200, { items: [{ id: 'a' }] }), reply(200, { items: [{ id: 'z' }] }), reply(401, {}));
    const store = createStore({ storeKey: 'sck_x', baseUrl: 'https://shop.test/', fetch });
    assert.deepEqual(await store.products(null), []);
    assert.equal(calls.length, 0);
    const ids = Array.from({ length: 51 }, (_, i) => `p${i}`);
    assert.deepEqual((await store.products([...ids, 'p0'], { next: { revalidate: 60 } })).map((p) => p.id), ['a', 'z']);
    assert.equal(calls[0].url.origin + calls[0].url.pathname, 'https://shop.test/store/v1/products');
    assert.equal(calls[0].url.searchParams.get('ids').split(',').length, 50);
    assert.equal(calls[1].url.searchParams.get('ids'), 'p50');
    assert.equal(calls[0].headers.get('x-store-key'), 'sck_x');
    assert.deepEqual(calls[0].init.next, { revalidate: 60 });
    await assert.rejects(store.products(['p1']), (e) => e instanceof StuvGraphError && e.status === 401);
    assert.equal(formatPrice(1250, 'USD', 'en-US'), '$12.50');
});
