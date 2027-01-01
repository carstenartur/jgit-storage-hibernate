'use strict';
importScripts('./GitText.js');

// The exclusive sync handle serializes writers, including separate tabs.
// A logical file consists of immutable ranges in one append-only OPFS file.
function storage(handle, state, metrics) {
    return {
        size(file) { return state.files[file]?.length ?? -1; },
        append(file, bytes) {
            if (!bytes.length || bytes.length > 65536) throw Error('Invalid block length');
            const extent = state.files[file] ??= {length:0, ranges:[]};
            let done = 0;
            while (done < bytes.length) {
                const n = handle.write(bytes.subarray(done), {at:state.end + done});
                if (!n) throw Error('Short OPFS write');
                done += n;
            }
            extent.ranges.push([extent.length, state.end, done]);
            extent.length += done;
            state.end += done;
            metrics.writes++;
            metrics.written += done;
            metrics.maxWrite = Math.max(metrics.maxWrite,done);
        },
        read(file, position, length) {
            const extent = state.files[file];
            if (!extent || position < 0 || length > 65536 || position + length > extent.length)
                throw Error('Invalid DFS read');
            const bytes = new Int8Array(length);
            let low = 0, high = extent.ranges.length;
            while (low < high) {
                const mid = Math.floor((low + high) / 2);
                if (extent.ranges[mid][0] <= position) low = mid + 1;
                else high = mid;
            }
            let done = 0;
            for (let i = low-1; done < length; i++) {
                const [start, offset, size] = extent.ranges[i];
                const skip = position + done - start;
                if (skip < 0 || skip >= size) throw Error('Invalid extent');
                const end = Math.min(length, done + size - skip);
                let at = offset + skip;
                while (done < end) {
                    const n = handle.read(bytes.subarray(done,end),{at});
                    if (!n) throw Error('Truncated pack');
                    at += n;
                    done += n;
                }
            }
            metrics.reads++;
            metrics.read += length;
            metrics.maxRead = Math.max(metrics.maxRead,length);
            return bytes;
        }
    };
}

async function publish(manifest,state) {
    const writer = await manifest.createWritable();
    try {
        await writer.write(JSON.stringify(state));
        await writer.close();
    } catch (error) {
        await writer.abort().catch(() => {});
        throw error;
    }
}

async function transaction({name, op, ref='', source='', path='', text='', message='', seconds}) {
    if (typeof name !== "string" || !/^[a-zA-Z0-9_-]{1,80}$/.test(name)) throw Error('Invalid repository key');
    const root = await navigator.storage.getDirectory();
    const dir = await root.getDirectoryHandle('jgit-dfs-'+name,{create:true});
    const data = await dir.getFileHandle('objects',{create:true});
    const handle = await data.createSyncAccessHandle();
    try {
        const manifest = await dir.getFileHandle('manifest',{create:true});
        const raw = await (await manifest.getFile()).text();
        const state = raw ? JSON.parse(raw) : {version:1,end:0,catalog:'',files:{}};
        if (state.version !== 1 || !Number.isSafeInteger(state.end) || state.end < 0 ||
            state.end > handle.getSize() || (!raw && handle.getSize())) throw Error('Invalid DFS manifest');
        if (!raw) await publish(manifest,state);
        // Drop unpublished data left by an interrupted transaction.
        if (handle.getSize() > state.end) handle.truncate(state.end);
        const metrics = {reads:0,read:0,maxRead:0,writes:0,written:0,maxWrite:0};
        self.blocks = storage(handle,state,metrics);
        const result = self.dfs(crypto.randomUUID(),state.catalog,op,ref,source,path,text,message,seconds);
        const start = result.indexOf(':') + 1;
        const end = start + Number(result.slice(0,start-1));
        if (!start || !Number.isSafeInteger(end) || end > result.length) throw Error('Invalid result');
        if (op !== 'read' && op !== 'list') {
            state.catalog = result.slice(start,end);
            handle.flush();
            await publish(manifest,state);
        }
        return {value:result.slice(end),metrics,bytes:state.end};
    } finally { self.blocks = null; handle.close(); }
}

self.onmessage = async ({data}) => {
    try { self.postMessage(await transaction(data)); }
    catch (error) { self.postMessage({error:String(error),stack:error.stack}); }
};
