const assert = require('node:assert/strict');
const fs = require('node:fs');
const {chromium} = require('playwright');

async function run(profile, action, arg) {
    const context = await chromium.launchPersistentContext(profile, {
        executablePath:process.env.CHROME, headless:true
    });
    try {
        const page = await context.newPage();
        await context.route('https://localhost/**', route => {
            const file = new URL(route.request().url()).pathname;
            if (['/dfs.mjs','/dfs-worker.js','/GitText.js'].includes(file))
                return route.fulfill({path:(file==='/GitText.js'?'target/js':'target/classes')+file,
                                      contentType:'text/javascript'});
            return route.fulfill({contentType:'text/html',body:'<!doctype html><title>DFS</title>'});
        });
        await page.goto('https://localhost/');
        return await page.evaluate(action,arg);
    } finally { await context.close(); }
}

async function verify() {
    const profile = fs.mkdtempSync(require('node:path').resolve('target/opfs-'));
    try {
        const before = await run(profile, async () => {
            const {openRepository} = await import('./dfs.mjs');
            const repo = openRepository('workspace');
            const path = 'architecture.taxdsl';
            const main = 'refs/heads/main';
            const base = await repo.commit('main','',path,'base','first');
            const variant = await repo.branch('draft/a',main);
            const tag = await repo.tag('baseline',main);
            const draft = await repo.commit('draft/a',variant.value,path,'draft ä','change');
            const annotated = await repo.tag('review','refs/heads/draft/a','reviewed');
            const changed = await repo.commit('main',base.value,path,'changed','second');
            let seed = 41;
            const chars = Array.from({length:400000},() => {
                seed = Math.imul(seed,1664525)+1013904223 | 0;
                return String.fromCharCode(32+((seed>>>16)%90));
            }).join('');
            const large = await repo.commit('main',changed.value,'notes.txt',chars,'large');
            let rejected = 0;
            for (const attempt of [
                () => repo.commit('main',base.value,path,'wrong','stale'),
                () => repo.tag('baseline',main),
                () => repo.branch('bad..name',main)
            ]) {
                try { await attempt(); } catch { rejected++; }
            }
            const refs = await repo.list();
            const root = await navigator.storage.getDirectory();
            const dir = await root.getDirectoryHandle('jgit-dfs-workspace');
            const file = await dir.getFileHandle('objects');
            // Simulate an interrupted append after data flush, before manifest publication.
            const writer = await file.createWritable({keepExistingData:true});
            await writer.seek(large.bytes);
            await writer.write('unpublished');
            await writer.close();
            return {base,variant,tag,draft,annotated,large,rejected,refs};
        });
        assert.equal(before.rejected,3);
        assert.equal(before.variant.bytes,before.base.bytes);
        assert.equal(before.tag.bytes,before.base.bytes);
        assert.equal(before.variant.metrics.written+before.tag.metrics.written,0);
        assert.equal(before.annotated.value.length,40);
        assert.notEqual(before.annotated.value,before.draft.value);
        assert.ok(before.large.metrics.writes >= 5 && before.large.metrics.maxWrite <= 65536);
        console.log('DFS large write',before.large.metrics);
        const after = await run(profile, async () => {
            const {openRepository} = await import('./dfs.mjs');
            const repo = openRepository('workspace');
            const names = ['heads/main','heads/draft/a','tags/baseline','tags/review'];
            const values = [];
            for (const n of names) values.push(await repo.read('refs/'+n,'architecture.taxdsl'));
            const big = await repo.read('refs/heads/main','notes.txt');
            let seed = 41;
            for (const c of big.value) {
                seed = Math.imul(seed,1664525)+1013904223 | 0;
                if (c.charCodeAt(0) !== 32+((seed>>>16)%90)) throw Error('Data mismatch');
            }
            const other = await openRepository('other').list();
            const root = await navigator.storage.getDirectory();
            const dir = await root.getDirectoryHandle('jgit-dfs-workspace');
            const file = await dir.getFileHandle('objects');
            const size = (await file.getFile()).size;
            return {size,values,refs:await repo.list(),length:big.value.length,metrics:big.metrics,other};
        });
        assert.deepEqual(after.values.map(x=>x.value),['changed','draft ä','base','draft ä']);
        assert.equal(after.size,before.large.bytes);
        assert.equal(after.length,400000);
        assert.equal(after.other.value,'');
        assert.equal(after.refs.value,before.refs.value);
        assert.equal(after.refs.value.trim().split('\n').length,4);
        assert.equal(after.refs.metrics.read,0);
        assert.ok(after.metrics.reads > 4 && after.metrics.maxRead <= 65536);
        assert.ok(after.values[2].metrics.read < before.large.bytes);
        console.log('DFS restart passed, branch/tag reads',after.values.map(x=>x.metrics.read),
                    'large read',after.metrics);
    } finally { fs.rmSync(profile,{recursive:true,force:true}); }
}
module.exports = verify;
if (require.main === module) verify().catch(e=>{console.error(e);process.exitCode=1;});
