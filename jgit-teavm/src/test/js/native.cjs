const {execFileSync} = require('node:child_process');
const fs = require('node:fs');
const path = require('node:path');
const assert = require('node:assert/strict');

const dir = fs.mkdtempSync(path.resolve('target/native-'));
const env = {...process.env, GIT_DIR:dir, GIT_CONFIG_NOSYSTEM:'1',
    GIT_CONFIG_GLOBAL: path.join(dir,'empty-config'),
    GIT_AUTHOR_NAME:'Tester', GIT_COMMITTER_NAME:'Tester',
    GIT_AUTHOR_EMAIL:'test@example.org', GIT_COMMITTER_EMAIL:'test@example.org',
    GIT_AUTHOR_DATE:'1700000000 +0000', GIT_COMMITTER_DATE:'1700000000 +0000'};
const git = (args,input) => execFileSync('git',args,{env,input,encoding:'utf8'}).trim();
try {
    git(['init','--bare','--object-format=sha1','-q',dir]);
    const blob = git(['hash-object','-w','--stdin'],'Hello\n');
    const tree = git(['mktree'],'100644 blob '+blob+'\thello.txt\n');
    const first = git(['commit-tree',tree],'first');
    const second = git(['commit-tree',tree,'-p',first],'second');
    assert.equal(require('../../../target/js/GitText.js').repository(),first+' '+second);
    console.log('Native Git commit IDs match',first,second);
} finally { fs.rmSync(dir,{recursive:true,force:true}); }
