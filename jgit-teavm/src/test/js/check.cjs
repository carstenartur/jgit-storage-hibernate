const assert = require('node:assert/strict');
const path = require('node:path');

function check(g, reference) {
    let count = 0;
    eq(g.rawId(), "000102030405060708090a0b0c0d0e0f10111213");
    eq(g.delta(), 42);
    eq(g.normalizeId("E69DE29BB2D1D6434B8B29AE775AD8C2E48C5391"), "e69de29bb2d1d6434b8b29ae775ad8c2e48c5391");
    eq(g.normalizeId("invalid"), null);
    eq(g.merge("", "", "Grüße 🌍"), "Grüße 🌍");
    function eq(actual, expected) {
        if (actual !== expected) throw Error(JSON.stringify({count, actual, expected}));
        count++;
    }
    eq(g.diff('', ''), '[]');
    eq(g.diff('', 'one\n'), '[[0,0,0,1]]');
    eq(g.diff('one\n', ''), '[[0,1,0,0]]');
    eq(g.diff('a\nb\nc\n', 'x\nb\ny\n'), '[[0,1,0,1],[2,3,2,3]]');
    eq(g.diff('a', 'a\n'), '[[0,1,0,1]]');
    eq(g.merge('a\nb\nc\n', 'x\nb\nc\n', 'a\nb\nz\n'), 'x\nb\nz\n');
    eq(g.merge('a', 'b', 'c'), null);
    eq(g.merge('a', 'x', 'x'), 'x');
    eq(g.merge('old', 'old', 'Grüße 🌍'), 'Grüße 🌍');
    eq(g.merge('a\r\n', 'b\r\n', 'a\r\n'), 'b\r\n');
    eq(g.merge('a', '', 'a'), '');
    for (let i = 0; i < 100; i++) {
        const base = Array.from({length: 15}, (_, k) => k + '-' + i + '\n');
        const left = base.slice(), right = base.slice(), combined = base.slice();
        const a = i % 6, b = 8 + i % 7;
        left[a] = combined[a] = 'L\n';
        right[b] = combined[b] = 'R\n';
        eq(g.merge(base.join(''), left.join(''), right.join('')), combined.join(''));
        eq(g.diff(base.join(''), left.join('')), JSON.stringify([[a,a+1,a,a+1]]));
    }
    eq(g.repository(), "ccb39635e68548774ad3dfd8e2b0f03333eb9247 f96b1ece8e001f6f5ebce9e7acc14d922f4b3eb6");
    const one = g.append("", "ä🌍", "first", 1700000000);
    const two = g.append(one, "two", "second", 1700000001);
    eq(two, reference);
    eq(g.readRevision(two,0), "two");
    eq(g.readRevision(two,1), "ä🌍");
    eq(g.readRevision(two,2), null);
    let rejected = false;
    try { g.readRevision(two.replace("dHdv","eHdv"),0); } catch { rejected = true; }
    eq(rejected, true);
    for (const size of [0,1,8192,65536,262144]) {
        const body = "abcä\n".repeat(Math.ceil(size/5)).slice(0,size);
        const first = g.append("",body,"initial",1700000000);
        const next = g.append(first,body,"same content",1700000001);
        eq(g.readRevision(next,0),body);
        eq(g.readRevision(next,1),body);
    }
    return count;
}
const dir = path.resolve('target/js');
const reference = require('node:fs').readFileSync('target/reference.snapshot','utf8');
const count = check(require(path.join(dir, 'GitText.js')), reference);
console.log('Node checks passed', count);
require("./native.cjs");

async function browserTest() {
    const {chromium} = require('playwright');
    const browser = await chromium.launch({executablePath:process.env.CHROME, headless:true});
    try {
        const page = await browser.newPage();
        await page.route('https://localhost/**', route => {
            const url = new URL(route.request().url());
            if (url.pathname === '/storage.mjs')
                return route.fulfill({path:'target/classes/storage.mjs', contentType:'text/javascript'});
            return route.fulfill({contentType:'text/html',body:'<!doctype html><title>Local test</title>'});
        });
        await page.goto('https://localhost/');
        await page.addScriptTag({path:path.join(dir,'GitText.js')});
        const passed = await page.evaluate('('+check+')(self,'+JSON.stringify(reference)+')');
        assert.equal(passed, count);
        console.log('Chromium', browser.version(), 'checks passed', passed);
        for (const backend of ['indexedDB','opfs']) {
            const empty = await page.evaluate(async backend => {
                const {repositoryStore} = await import('/storage.mjs');
                const store = repositoryStore(backend,'test');
                const initial = await store.load();
                await store.save(self.append('', 'ä🌍', 'first', 1700000000));
                return initial;
            },backend);
            assert.equal(empty,null);
            await page.reload();
            await page.addScriptTag({path:path.join(dir,'GitText.js')});
            await page.evaluate(async backend => {
                const {repositoryStore} = await import('/storage.mjs');
                const store = repositoryStore(backend,'test');
                await store.save(self.append(await store.load(),'two','second',1700000001));
            },backend);
            await page.reload();
            await page.addScriptTag({path:path.join(dir,'GitText.js')});
            const result = await page.evaluate(async backend => {
                const {repositoryStore} = await import('/storage.mjs');
                const snapshot = await repositoryStore(backend,'test').load();
                return [snapshot,self.readRevision(snapshot,0),self.readRevision(snapshot,1)];
            },backend);
            assert.deepEqual(result,[reference,'two','ä🌍']);
            console.log(backend, 'passed two reloads');
        }
    } finally { await browser.close(); }
}
if (process.argv[2] === 'browser') {
    browserTest().then(require("./dfs.cjs")).catch(error => { console.error(error); process.exitCode = 1; });
}
