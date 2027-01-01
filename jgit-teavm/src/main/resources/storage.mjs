// One complete snapshot per key. Write only after the synchronous Git call has finished.
function key(name) {
    if (!/^[A-Za-z0-9_-]{1,80}$/.test(name)) throw new TypeError('Invalid repository key');
    return 'jgit-' + name + '.snapshot';
}

async function transaction(name, value) {
    const db = await new Promise((resolve, reject) => {
        const request = indexedDB.open('jgit-teavm-v1', 1);
        request.onupgradeneeded = () => request.result.createObjectStore('snapshots');
        request.onsuccess = () => resolve(request.result);
        request.onerror = () => reject(request.error);
    });
    try {
        return await new Promise((resolve, reject) => {
            const write = value !== undefined;
            const tx = db.transaction('snapshots', write ? 'readwrite' : 'readonly');
            const store = tx.objectStore('snapshots');
            const request = write ? store.put(value, name) : store.get(name);
            tx.oncomplete = () => resolve(write ? undefined : request.result ?? null);
            tx.onabort = () => reject(tx.error ?? new Error('Transaction aborted'));
        });
    } finally { db.close(); }
}

export function repositoryStore(backend, name) {
    const file = key(name);
    if (!['opfs', 'indexedDB'].includes(backend)) throw new TypeError('Unknown storage backend');
    return {
        async save(snapshot) {
            if (typeof snapshot !== 'string' || !snapshot.length) throw new TypeError('Missing snapshot');
            if (backend === 'indexedDB') return transaction(file, snapshot);
            const root = await navigator.storage.getDirectory();
            const handle = await root.getFileHandle(file, {create:true});
            const writer = await handle.createWritable();
            try {
                await writer.write(snapshot);
                await writer.close();
            } catch (error) {
                await writer.abort().catch(() => {});
                throw error;
            }
        },
        async load() {
            if (backend === 'indexedDB') return transaction(file);
            const root = await navigator.storage.getDirectory();
            try {
                const handle = await root.getFileHandle(file);
                return await (await handle.getFile()).text();
            } catch (error) {
                if (error.name === 'NotFoundError') return null;
                throw error;
            }
        }
    };
}
