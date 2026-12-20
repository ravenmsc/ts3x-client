// Exercise the self-contained guide logic in a minimal DOM stub (not a visual browser test).
const vm = require('node:vm'),fs = require('node:fs'),assert = require('node:assert/strict');
class Element {
  constructor() { this.dataset={};this.classList={add(){},remove(){},toggle(){}};this.innerHTML=''; this.hidden=false;this.style={}; }
  querySelector(){ return new Element(); } querySelectorAll(){return [];} contains(){return false;} addEventListener(){} setAttribute(){} removeAttribute(){} focus(){} append(){} remove(){} 
}
const nodes={};
const document=new Element();
document.getElementById=id=>nodes[id]??=new Element();
document.documentElement=new Element();
document.activeElement=new Element();
document.createElement=()=>new Element();
const context=vm.createContext({document,window:new Element(),localStorage:{getItem(){return null},setItem(){}},history:{pushState(){},replaceState(){}}, location:{search:'?lang=en',hash:'#streams',protocol:'file:'},URL,URLSearchParams,TextEncoder,btoa:s=>Buffer.from(s,'latin1').toString('base64'),atob:s=>Buffer.from(s,'base64').toString('latin1'),TextDecoder, setTimeout:()=>0,clearTimeout(){},performance:{now:()=>1000},console});
const htmlSource = fs.readFileSync(require('node:path').join(__dirname,'../docs/index.html'),'utf8');
const gradle = fs.readFileSync(require('node:path').join(__dirname,'../app/build.gradle.kts'),'utf8');
const version = gradle.match(/versionName = "([^"]+)"/)[1];
const code = gradle.match(/versionCode = (\d+)/)[1];
assert.ok(htmlSource.includes(version+' ('+code+')'), 'Guide version differs from the app');
vm.runInContext(htmlSource.split('<script>').at(-1).split('</script>')[0],context);
const run=src=>vm.runInContext(src,context);
for(const lang of ['en','ru']){
 run("language='"+lang+"'; lessonIndex=lessons.findIndex(l=>l.id==='streams'); resetState(); updateLocale(); renderGuide(); renderApp()");
 const action=(a,p)=>run("handleAppAction("+JSON.stringify(a)+", {dataset:"+JSON.stringify(p||{})+"})");
 const input=(name,value,checked)=>run("updateInput("+JSON.stringify({name,value,checked})+")");
 const step=(n)=>assert.equal(run('stepIndex'),n);
 const html=()=>run("app.innerHTML");
 assert.match(html(),/data-target="share-screen"[\s\S]+data-target="mic"[\s\S]+data-target="ptt"[\s\S]+data-target="audio-settings"/);
 assert.match(html(),/data-publisher="Nova"[\s\S]*?class="stream-badge" aria-hidden="true">2<\/span>/);
 action('watch',{publisher:'Nova'}); step(1);
 assert.match(html(),/class="live-viewers"[^>]*>.*?aria-hidden="true">3<\/span>/);
 const h=html(); action('viewer-toggle'); step(2); assert.equal(run('state.controls'),false);assert.equal(html(),h);
 action('viewer-toggle');step(3);assert.equal(run('state.controls'),true);
 action('watch-close');step(4);
 action('share-screen');step(5);
 assert.match(html(),/data-target="stream-source-camera"/);
 action('stream-choice',{property:'source',choice:'camera'});step(6);
 assert.match(html(),/data-target="stream-camera-rear"/);
 action('stream-choice',{property:'source',choice:'screen'});step(7);
 action('stream-choice',{property:'scope',choice:'single'});step(8);
 action('stream-choice',{property:'quality',choice:'1080'});step(9);
 input('stream-audio-toggle','on',true);step(10);
 action('stream-start');step(11);
 assert.equal(run('state.draft.scope'),'single');
 action('capture');step(12);
 assert.equal(run('state.sharing'),true);
 assert.match(html(),/data-target="watch-self"/);
 assert.doesNotMatch(run("streamButton('Mika')"),/class="stream-badge"/);
 action('watch',{publisher:'Mika'});step(13);
 assert.match(html(),/class="live-viewers"[^>]*>.*?aria-hidden="true">0<\/span>/);
 action('watch-close');step(14);assert.equal(run('state.sharing'),true);
 action('share-screen');step(15);assert.equal(run('state.sharing'),false);
 assert.equal(run('finished.includes("streams")'),true);
 action('share-screen');assert.equal(run('state.draft.captureAudio'),false);
 assert.equal(run('state.draft.quality'),'1080');
 action('stream-choice',{property:'source',choice:'camera'});
 action('stream-choice',{property:'camera',choice:'rear'});
 action('stream-choice',{property:'quality',choice:'480'});
 input('stream-audio-toggle','on',true);
 action('stream-start');assert.equal(run('state.modal'),'camera-consent');
 action('capture');assert.equal(run('state.mic'),true);
 action('share-screen');assert.equal(run('state.mic'),false);
 run("lessonIndex=lessons.findIndex(l=>l.id==='invite'); resetState(); renderApp()");
 action('invite');action('scan-qr');assert.match(html(),/data:image\/png;base64,/);
 action('scan-example');action('import');assert.equal(run('state.profile.host'),'voice.example.org');
 run("lessonIndex=lessons.findIndex(l=>l.id==='updates'); resetState(); renderApp()");
 action('settings');assert.match(html(),/Bluetooth audio \(stereo\)/);
 input('effect-noise','on',false);assert.equal(run('state.draft.effects.noise'),false);
 action('preview-update');assert.match(html(),/modals update-sheet/);
 action('update-later');assert.equal(run('state.modal'),'');
 run("lessonIndex=lessons.findIndex(l=>l.id==='chat'); resetState(); renderApp()");
 assert.match(html(),/message-badge/);
 action('member',{member:'Nova'});action('private-chat');assert.equal(run('state.unread.Nova'),undefined);
 assert.equal(run("formatMessage('[b]hello[/b]<script>')"),'<b>hello</b>&lt;script&gt;');
 for(let i=0;i<run('lessons.length');i++){
  run('lessonIndex='+i+';resetState();renderGuide();renderApp()');
  const target=run('step().target');
  assert.ok(html().includes('data-target="'+target+'"'), "Missing first step "+target);
 }
 console.log(lang,'all stream transitions and lesson entry states passed')
}
