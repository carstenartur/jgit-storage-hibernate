// One worker per operation. This also releases the JGit block cache after each request.
export function openRepository(name) {
    let queue = Promise.resolve();
    function send(args) {
        const next = queue.then(() => new Promise((resolve,reject) => {
            const worker = new Worker(new URL('./dfs-worker.js',import.meta.url));
            worker.onerror = event => { worker.terminate(); reject(Error(event.message)); };
            worker.onmessage = ({data}) => {
                worker.terminate();
                if (data.error) reject(Error(data.error+'\n'+data.stack));
                else resolve(data);
            };
            worker.postMessage({name,seconds:Math.floor(Date.now()/1000),...args});
        }));
        queue = next.catch(() => {});
        return next;
    }
    return {
        commit: (branch,expected,path,text,message) => send({op:'commit',ref:'refs/heads/'+branch,source:expected,path,text,message}),
        branch: (name,source) => send({op:'create',ref:'refs/heads/'+name,source}),
        tag: (name,source,message) => send({op:message===undefined?'create':'annotate',ref:'refs/tags/'+name,source,message}),
        read: (ref,path) => send({op:'read',ref,path}),
        list: () => send({op:'list'})
    };
}
