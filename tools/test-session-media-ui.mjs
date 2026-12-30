import assert from 'node:assert/strict';
import fs from 'node:fs';
import vm from 'node:vm';

const source = name => fs.readFileSync(new URL(name, import.meta.url), 'utf8');
for (const name of ['mobile-media.js','mobile-media.css'])
    assert.equal(source('./'+name),source('../app-shell/app/src/main/assets/'+name));

function fixture() {
    let active = null, inserted = [], observer;
    class El {
        constructor(name) { this.name=name; this.children=[]; this.attrs={}; this.handlers={}; this.nodeType=1; this.isConnected=true; }
        append(...els) { for(const e of els){this.children.push(e);e.parent=this;} }
        appendChild(e) { this.append(e); }
        contains(e) { return e===this || this.children.some(c=>c.contains(e)); }
        closest(s) { return this.matches(s)?this:this.parent?.closest(s); }
        matches(s) { return s===this.name || s==='.'+this.className || s==='[data-media-preview]' && 'data-media-preview' in this.attrs; }
        querySelectorAll(s) {return this.children.flatMap(c=>[...(c.matches(s)?[c]:[]),...c.querySelectorAll(s)]);}
        querySelector(s) {return this.querySelectorAll(s)[0];}
        addEventListener(k,fn) {(this.handlers[k]??=[]).push(fn);}
        click(trusted=true) {let blocked=false;this.handlers.click.forEach(fn=>fn({isTrusted:trusted,preventDefault(){blocked=true;},stopPropagation(){}}));return !blocked;}
        setAttribute(k,v){this.attrs[k]=v;}
        getAttribute(k){return this.attrs[k];}
        removeAttribute(k){delete this.attrs[k];}
        remove(){this.parent.children=this.parent.children.filter(c=>c!==this);}
        focus(){active=this;}
    }
    const body=new El('body'), composer=new El('[data-composer-card]'),editor=new El('[contenteditable="true"]');
    const card=new El('[data-presented-file]'), output=new El('.nyYjTG_cardPreview[title]');
    output.title='/workspace/a b.mp4'; composer.append(editor);card.append(output);body.append(card,composer);
    const window={getSelection:()=>({rangeCount:1,anchorNode:active,focusNode:active,collapseToEnd(){}})};
    window.top=window;
    const location={href:'http://localhost/session/1'};
    vm.runInNewContext(source('./mobile-media.js'),{window,location,document:{body,documentElement:{lang:'en'},createElement:n=>new El(n),
        execCommand:(cmd,_,text)=>{assert.equal(cmd,'insertText');assert.equal(active,editor);inserted.push(text);return true;}},
        crypto:{randomUUID:()=>'ticket'},MutationObserver:class{constructor(fn){observer=fn;}observe(){}}});
    const [choose,last,status]=composer.querySelector('.dsh-media-tools').children;
    return {window,choose,last,status,card,output,observer,location,inserted};
}
const {window,choose,last,status,card,output,observer,location,inserted}=fixture();
assert.equal(choose.click(false),false);
assert.ok(choose.click());assert.equal(choose.click(),false);
assert.equal(window.__dshMediaResult('other','bad',false),false);
assert.ok(window.__dshMediaResult('ticket',null,false));assert.equal(status.textContent,'');
assert.ok(choose.click()); assert.ok(window.__dshMediaResult('ticket',null,true));assert.match(status.textContent,/failed/);
assert.ok(choose.click());assert.ok(window.__dshMediaResult('ticket','/workspace/media.mp4',false));
assert.deepEqual(inserted,[' /workspace/media.mp4 ']);assert.equal(last.hidden,false);
assert.ok(choose.click());location.href+='new';assert.equal(window.__dshMediaResult('ticket','wrong',false),false);assert.equal(inserted.length,1);
assert.equal(card.querySelector('[data-media-preview]').getAttribute('href'),'dsh-media://preview?path=%2Fworkspace%2Fa%20b.mp4');
output.title='/workspace/new.png';observer([{type:'attributes',target:output}]);
assert.match(card.querySelector('[data-media-preview]').getAttribute('href'),/new.png$/);
output.title='/workspace/secret.txt';observer([{type:'attributes',target:output}]);assert.ok(!card.querySelector('[data-media-preview]'));
console.log('PASS asset parity, trusted selection, reentry, cancel/retry, editor insert, stale session, recycled cards');
