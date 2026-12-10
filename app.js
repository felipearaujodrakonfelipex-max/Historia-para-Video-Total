const $ = (id) => document.getElementById(id);
let scenes = [];
let characters = [];
let sceneIndex = 0;
let renderBusy = false;
let projectId = (() => { try { return localStorage.getItem('hvt-active-project') || 'local-project'; } catch (_) { return 'local-project'; } })();
let saveTimer = null;
let dbPromise = null;
let saveQueue = Promise.resolve();
let nativeVoices = [];


// Persistência local: IndexedDB guarda roteiro, elenco e cenas no próprio aparelho.
function openProjectDB(){
  if(dbPromise) return dbPromise;
  dbPromise = new Promise((resolve,reject)=>{
    const req=indexedDB.open('HistoriaVideoTotalDB',1);
    req.onupgradeneeded=()=>{const db=req.result;if(!db.objectStoreNames.contains('projects'))db.createObjectStore('projects',{keyPath:'id'})};
    req.onsuccess=()=>{const db=req.result;db.onversionchange=()=>{db.close();dbPromise=null};resolve(db)};
    req.onerror=()=>{dbPromise=null;reject(req.error)};
    req.onblocked=()=>{dbPromise=null;reject(new Error('O banco local está bloqueado por outra aba.'))};
  });
  return dbPromise;
}
function createProjectId(){
  const token = window.crypto && typeof window.crypto.randomUUID === 'function'
    ? window.crypto.randomUUID()
    : Date.now().toString(36) + '-' + Math.random().toString(36).slice(2);
  return 'project-' + token;
}
async function refreshProjectPicker(){
  const picker=$('projectPicker');
  if(!picker) return;
  try{
    const db=await openProjectDB();
    const items=await new Promise((resolve,reject)=>{
      const req=db.transaction('projects','readonly').objectStore('projects').getAll();
      req.onsuccess=()=>resolve(req.result||[]);
      req.onerror=()=>reject(req.error);
    });
    items.sort((a,b)=>(b.updatedAt||0)-(a.updatedAt||0));
    picker.replaceChildren();
    const placeholder=document.createElement('option');
    placeholder.value='';
    placeholder.textContent='Abrir projeto salvo…';
    picker.appendChild(placeholder);
    for(const item of items){
      const option=document.createElement('option');
      option.value=item.id;
      option.textContent=(item.title||'Projeto sem título')+' · '+new Date(item.updatedAt||0).toLocaleDateString('pt-BR');
      picker.appendChild(option);
    }
    picker.value=projectId;
  }catch(_){ /* A interface continua utilizável se o armazenamento estiver indisponível. */ }
}
function normalizeSceneList(items){
  return items.filter(item=>item&&typeof item==='object').map((item,index)=>({
    ...item,
    title:typeof item.title==='string'&&item.title.trim()?item.title:'Cena '+String(index+1).padStart(2,'0'),
    text:typeof item.text==='string'?item.text:'',
    dialogues:Array.isArray(item.dialogues)?item.dialogues.filter(entry=>entry&&typeof entry==='object'):[],
    narration:typeof item.narration==='string'?item.narration:'',
    segments:Array.isArray(item.segments)?item.segments.filter(entry=>entry&&typeof entry==='object'&&typeof entry.text==='string'):[],
    durationMs:Number.isFinite(Number(item.durationMs))?Math.max(0,Number(item.durationMs)):0
  }));
}
function normalizeCharacterList(items){
  const seen=new Set();
  const palette=['#7c8cff','#ff8caa','#65cdbb','#f0b45c','#a78bfa','#5bc0eb','#e879a8','#8bcf78'];
  return items.filter(item=>item&&typeof item==='object').map((item,index)=>{
    const name=String(item.name||'').trim().replace(/\s+/g,' ');
    return {
      name,
      description:String(item.description||''),
      color:/^#[0-9a-f]{6}$/i.test(String(item.color||''))?item.color:palette[index%palette.length],
      voice:String(item.voice||'')
    };
  }).filter(item=>{
    const key=item.name.toLocaleLowerCase('pt-BR');
    if(!key||seen.has(key))return false;
    seen.add(key);return true;
  });
}
async function loadProject(id){
  if(!id) return;
  try{
    const db=await openProjectDB();
    const data=await new Promise((resolve,reject)=>{
      const req=db.transaction('projects','readonly').objectStore('projects').get(id);
      req.onsuccess=()=>resolve(req.result);
      req.onerror=()=>reject(req.error);
    });
    if(!data) return;
    projectId=id;
    try{localStorage.setItem('hvt-active-project',projectId)}catch(_){}
    $('storyText').value=data.story||'';
    $('episodeTitle').value=data.title||'';
    scenes=normalizeSceneList(Array.isArray(data.scenes)?data.scenes:[]);
    characters=normalizeCharacterList(Array.isArray(data.characters)?data.characters:[]);
    sceneIndex=Math.min(Math.max(0,Number(data.sceneIndex)||0),Math.max(0,scenes.length-1));
    $('wordCount').textContent=countWords($('storyText').value)+' palavras';
    renderScenes();renderCharacters();updatePreview();
    $('saveStatus').textContent='Projeto recuperado do armazenamento local.';
    await refreshProjectPicker();
  }catch(_){$('saveStatus').textContent='Não foi possível abrir este projeto salvo.';}
}
$('projectPicker')?.addEventListener('change',e=>loadProject(e.target.value));
async function saveProject(){
  const data={
    id:projectId,updatedAt:Date.now(),story:$('storyText').value,
    scenes:JSON.parse(JSON.stringify(scenes)),characters:JSON.parse(JSON.stringify(characters)),
    sceneIndex,title:$('episodeTitle').value
  };
  try{
    saveQueue=saveQueue.catch(()=>{}).then(async()=>{
      const db=await openProjectDB();
      await new Promise((resolve,reject)=>{
        const tx=db.transaction('projects','readwrite');
        tx.objectStore('projects').put(data);
        tx.oncomplete=resolve;
        tx.onerror=()=>reject(tx.error);
        tx.onabort=()=>reject(tx.error||new Error('Salvamento cancelado'));
      });
    });
    await saveQueue;
    try{localStorage.setItem('hvt-active-project',projectId)}catch(_){}
    $('saveStatus').textContent='Salvo neste aparelho · '+new Date().toLocaleTimeString('pt-BR',{hour:'2-digit',minute:'2-digit'});
    await refreshProjectPicker();
  }catch(e){$('saveStatus').textContent='Não foi possível salvar automaticamente neste navegador.';}
}
function scheduleSave(){clearTimeout(saveTimer);$('saveStatus').textContent='Salvando…';saveTimer=setTimeout(saveProject,150)}
async function restoreProject(){
  try{
    const db=await openProjectDB();
    const items=await new Promise((resolve,reject)=>{
      const req=db.transaction('projects','readonly').objectStore('projects').getAll();
      req.onsuccess=()=>resolve(req.result||[]);
      req.onerror=()=>reject(req.error);
    });
    const active=items.find(item=>item.id===projectId)||items.sort((a,b)=>(b.updatedAt||0)-(a.updatedAt||0))[0];
    if(active){projectId=active.id;await loadProject(projectId);}
    else{renderScenes();renderCharacters();updatePreview();await refreshProjectPicker();}
  }catch(e){$('saveStatus').textContent='Armazenamento local indisponível neste navegador.';}
}
function downloadJSON(name,data,type='application/json'){const blob=new Blob([JSON.stringify(data,null,2)],{type});const url=URL.createObjectURL(blob);const a=document.createElement('a');a.href=url;a.download=name;a.click();setTimeout(()=>URL.revokeObjectURL(url),3000)}
$('newProject').addEventListener('click',async()=>{
  if(!confirm('Criar um projeto novo? O projeto atual continuará salvo e poderá ser aberto na lista.'))return;
  projectId=createProjectId();
  $('storyText').value='';$('episodeTitle').value='';scenes=[];characters=[];sceneIndex=0;
  renderScenes();renderCharacters();updatePreview();$('wordCount').textContent='0 palavras';
  await saveProject();
});
$('exportProject').addEventListener('click',()=>downloadJSON('historia-para-video-projeto.json',{format:'historia-video-total-project',version:2,story:$('storyText').value,scenes,characters,title:$('episodeTitle').value}));
$('importProject').addEventListener('change',async e=>{
  const file=e.target.files?.[0];if(!file)return;
  try{
    if(file.size>24*1024*1024)throw new Error('Arquivo excede o limite de 24 MB');
    const data=JSON.parse(await file.text());
    if(!data||data.format!=='historia-video-total-project'||!Array.isArray(data.scenes)||!Array.isArray(data.characters))throw new Error('Formato inválido');
    projectId=createProjectId();
    $('storyText').value=typeof data.story==='string'?data.story:'';
    $('episodeTitle').value=typeof data.title==='string'?data.title:'';
    scenes=normalizeSceneList(data.scenes);characters=normalizeCharacterList(data.characters);sceneIndex=0;
    $('wordCount').textContent=countWords($('storyText').value)+' palavras';
    renderScenes();renderCharacters();updatePreview();await saveProject();
  }catch(err){alert('Não foi possível importar: arquivo de projeto inválido.')}
  e.target.value='';
});

function countWords(s){return (s.trim().match(/\S+/g)||[]).length}
$('storyText').addEventListener('input',()=>{ $('wordCount').textContent = countWords($('storyText').value)+' palavras'; scheduleSave(); });
document.querySelectorAll('.tab').forEach(btn=>btn.addEventListener('click',()=>{
  document.querySelectorAll('.tab,.panel').forEach(x=>x.classList.remove('active'));
  btn.classList.add('active'); $(btn.dataset.tab).classList.add('active');
  if(btn.dataset.tab==='studio') updatePreview();
}));
function loadNativeVoices(){
  if(!window.AndroidVideo||typeof AndroidVideo.getVoices!=='function')return;
  try{
    const voices=JSON.parse(AndroidVideo.getVoices()||'[]');
    nativeVoices=voices;
    if(!voices.length)return;
    const select=$('charVoice');select.innerHTML='<option value="">Padrão do aparelho</option>'+voices.map(v=>`<option value="${escapeHtml(v.name)}">${escapeHtml(v.name)} (${escapeHtml(v.locale)})</option>`).join('');
  }catch(e){console.warn('Não foi possível listar vozes locais',e)}
}
loadNativeVoices();
$('charName').addEventListener('input', ()=>{$('avatarPreview').textContent=$('charName').value.trim().charAt(0).toUpperCase()||'?';$('avatarPreview').style.background=$('charColor').value});
$('charColor').addEventListener('input',()=>{$('avatarPreview').style.background=$('charColor').value});
$('makeScenes').addEventListener('click',()=>{
  const raw=$('storyText').value.trim();
  if(!raw){alert('Escreva sua história primeiro.');return}
  if(scenes.length && !confirm('Organizar novamente vai substituir a divisão atual das cenas. O roteiro e os personagens continuarão salvos. Deseja continuar?'))return;
  const parsed=window.HVTStoryParser.parse(raw,characters,nativeVoices);
  scenes=parsed.scenes; characters=normalizeCharacterList([...characters,...parsed.characters]);
  sceneIndex=0; renderScenes(); renderCharacters(); updatePreview(); scheduleSave();
  document.querySelector('[data-tab="studio"]').click();
});
function renderScenes(){
  $('sceneList').innerHTML=scenes.map((s,i)=>`<div class="scene-card ${i===sceneIndex?'selected':''}" data-scene="${i}"><div class="scene-num">${String(i+1).padStart(2,'0')}</div><div><strong>${escapeHtml(s.title||'Cena '+(i+1))}</strong><p>${escapeHtml((s.text||'').slice(0,150))}${(s.text||'').length>150?'…':''}</p></div></div>`).join('');
  $('scenePosition').textContent=scenes.length?`${sceneIndex+1} / ${scenes.length}`:'0 / 0';
  $('timelineInfo').textContent=scenes.length?`${scenes.length} cenas · sequência completa`:'Nenhuma cena';
  $('timeline').innerHTML=scenes.map((s,i)=>`<button class="timeline-block ${i===sceneIndex?'active':''}" data-timeline="${i}"><small>CENA ${String(i+1).padStart(2,'0')}</small>${escapeHtml((s.text||'').slice(0,36))}</button>`).join('');
  document.querySelectorAll('[data-scene],[data-timeline]').forEach(el=>el.addEventListener('click',()=>selectScene(Number(el.dataset.scene??el.dataset.timeline))));
  const editor=$('sceneEditor');editor.hidden=!scenes.length;
  if(scenes.length){$('editSceneNumber').textContent=`${sceneIndex+1} / ${scenes.length}`;$('editSceneText').value=scenes[sceneIndex]?.text||'';}
}
function selectScene(i){if(!scenes.length)return;sceneIndex=Math.max(0,Math.min(i,scenes.length-1));renderScenes();updatePreview();scheduleSave();}
function rebuildSceneContent(scene,text){
  const oldSpeakerNames=new Set();
  for(const item of scenes){
    const parsedOld=window.HVTStoryParser.parse(item.text||'',[],nativeVoices);
    for(const character of parsedOld.characters)oldSpeakerNames.add(String(character.name).toLocaleLowerCase('pt-BR'));
  }
  const previousCharacters=normalizeCharacterList(characters);
  const previousByName=new Map(previousCharacters.map(item=>[item.name.toLocaleLowerCase('pt-BR'),item]));
  const manualCharacters=previousCharacters.filter(item=>!oldSpeakerNames.has(item.name.toLocaleLowerCase('pt-BR')));
  const parsed=window.HVTStoryParser.parse(text,[],nativeVoices);
  const segments=[];
  let offset=0;
  for(const parsedScene of parsed.scenes){
    for(const segment of parsedScene.segments||[]){
      segments.push({...segment,startMs:offset+Math.max(0,Number(segment.startMs)||0)});
    }
    offset+=Math.max(1000,Number(parsedScene.durationMs)||0);
  }
  scene.text=text;
  scene.segments=segments;
  scene.dialogues=segments.filter(item=>item.type==='dialogue').map(item=>({
    character:item.character,text:item.text,startMs:item.startMs,durationMs:item.durationMs
  }));
  scene.narration=segments.filter(item=>item.type==='narration').map(item=>item.text).join(' ').trim();
  scene.durationMs=Math.max(1000,offset);
  const allSpeakers=new Map();
  for(const item of scenes){
    const parsedScene=window.HVTStoryParser.parse(item.text||'',[],nativeVoices);
    for(const found of parsedScene.characters){
      const key=found.name.toLocaleLowerCase('pt-BR');
      allSpeakers.set(key,previousByName.get(key)||found);
    }
  }
  characters=normalizeCharacterList([...manualCharacters,...allSpeakers.values()]);
}
$('saveScene').addEventListener('click',()=>{
  if(!scenes[sceneIndex])return;
  rebuildSceneContent(scenes[sceneIndex],$('editSceneText').value.trim());
  renderScenes();renderCharacters();updatePreview();scheduleSave();
});
$('deleteScene').addEventListener('click',()=>{if(!scenes[sceneIndex])return;if(!confirm('Excluir esta cena?'))return;scenes.splice(sceneIndex,1);sceneIndex=Math.max(0,sceneIndex-1);renderScenes();updatePreview();scheduleSave()});
$('addCharacter').addEventListener('click',()=>{
  const name=$('charName').value.trim(); if(!name){alert('Digite o nome do personagem.');return}
  if(characters.some(item=>String(item.name||'').toLocaleLowerCase('pt-BR')===name.toLocaleLowerCase('pt-BR'))){alert('Este personagem já está no elenco.');return}
  characters.push({name,description:$('charRole').value.trim(),color:$('charColor').value,voice:$('charVoice').value});
  $('charName').value='';$('charRole').value='';$('avatarPreview').textContent='?';renderCharacters();updatePreview();scheduleSave();
});
function renderCharacters(){
  $('characterList').innerHTML=characters.map((c,i)=>`<div class="character-card"><div class="avatar" style="background:${c.color}">${escapeHtml(String(c.name||'?').charAt(0).toUpperCase())}</div><div><strong>${escapeHtml(c.name)}</strong><p>${escapeHtml(c.description||'Sem descrição visual')}</p></div><button class="remove" data-remove="${i}" aria-label="Remover ${escapeHtml(c.name)}">Remover</button></div>`).join('');
  $('characterList').querySelectorAll('[data-remove]').forEach(b=>b.addEventListener('click',()=>{characters.splice(Number(b.dataset.remove),1);renderCharacters();updatePreview();scheduleSave()}));
}
function escapeHtml(s){return String(s).replace(/[&<>"']/g,c=>({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;',"'":'&#39;'}[c]))}
function activeSceneSegment(scene,timeMs){
  if(!scene)return null;
  const source=Array.isArray(scene.segments)&&scene.segments.length?scene.segments:
    (Array.isArray(scene.dialogues)?scene.dialogues:[]);
  let selected=null,selectedStart=-1;
  for(const item of source){
    if(!item||typeof item.text!=='string'||!item.text.trim())continue;
    const start=Math.max(0,Number(item.startMs)||0);
    const duration=Math.max(1,Number(item.durationMs)||window.HVTStoryParser.estimateSpeechMs(item.text));
    if(start<=timeMs&&timeMs<start+duration&&start>=selectedStart){selected=item;selectedStart=start;}
  }
  if(selected)return selected;
  if(!source.length&&scene.narration)return {type:'narration',text:scene.narration};
  return null;
}
function characterForSegment(segment){
  if(!segment||!segment.character)return characters[0]||null;
  const wanted=String(segment.character).trim().toLocaleLowerCase('pt-BR');
  return characters.find(item=>String(item.name||'').trim().toLocaleLowerCase('pt-BR')===wanted)||characters[0]||null;
}
function updatePreview(){
  const s=scenes[sceneIndex];
  const sceneText=String(s?.text||'');
  $('scenePosition').textContent=scenes.length?`${sceneIndex+1} / ${scenes.length}`:'0 / 0';
  $('previewLabel').textContent=`CENA ${String(sceneIndex+1).padStart(2,'0')}`;
  $('previewTitle').textContent=s?(sceneText.split(/[.!?]/)[0].slice(0,70)||'Cena'):'Seu episódio começa aqui';
  const segment=activeSceneSegment(s,0);
  $('previewSubtitle').textContent=segment?.text?String(segment.text).slice(0,170):(s?sceneText.slice(0,170):'Organize sua história para visualizar as cenas.');
  const c=characterForSegment(segment);
  $('sceneCharacter').textContent=c?String(c.name||'?').charAt(0).toUpperCase():'H';
  $('sceneCharacter').style.background=c?c.color:'linear-gradient(145deg,#a18cff,#70d8dc)';
}
$('prevScene').addEventListener('click',()=>{if(scenes.length){sceneIndex=(sceneIndex-1+scenes.length)%scenes.length;updatePreview();scheduleSave()}});
$('nextScene').addEventListener('click',()=>{if(scenes.length){sceneIndex=(sceneIndex+1)%scenes.length;updatePreview();scheduleSave()}});
$('readStory').addEventListener('click',()=>{
  const text=$('storyText').value.trim();if(!text){alert('Escreva uma história primeiro.');return}
  if(!('speechSynthesis' in window)){alert('Este navegador não oferece síntese de voz.');return}
  speechSynthesis.cancel();const utter=new SpeechSynthesisUtterance(text);utter.lang='pt-BR';speechSynthesis.speak(utter);
});
function canvasRoundRect(ctx,x,y,w,h,r){
  ctx.beginPath();
  if(typeof ctx.roundRect==='function')ctx.roundRect(x,y,w,h,r);
  else ctx.rect(x,y,w,h);
}
function drawFrame(ctx,w,h,scene,i,total,captionText,activeCharacter){
  const g=ctx.createLinearGradient(0,0,w,h);g.addColorStop(0,'#172844');g.addColorStop(.55,'#4a3c68');g.addColorStop(1,'#142b42');ctx.fillStyle=g;ctx.fillRect(0,0,w,h);
  const glow=ctx.createRadialGradient(w*.76,h*.25,5,w*.76,h*.25,w*.55);glow.addColorStop(0,'rgba(174,137,255,.45)');glow.addColorStop(1,'rgba(174,137,255,0)');ctx.fillStyle=glow;ctx.fillRect(0,0,w,h);
  ctx.fillStyle='rgba(255,255,255,.12)';for(let n=0;n<24;n++){let x=(n*173+i*31)%w,y=(n*97+i*17)%h;ctx.beginPath();ctx.arc(x,y,2+(n%3),0,Math.PI*2);ctx.fill()}
  const ch=activeCharacter||characters[0];const color=ch?ch.color:'#9b8cff';ctx.fillStyle=color;ctx.beginPath();ctx.arc(w*.23,h*.48,Math.min(w,h)*.105,0,Math.PI*2);ctx.fill();
  ctx.fillStyle='#11182a';ctx.beginPath();ctx.arc(w*.23,h*.48,Math.min(w,h)*.07,0,Math.PI*2);ctx.fill();
  ctx.fillStyle='#f5f4ff';ctx.textAlign='left';ctx.font=`700 ${Math.round(w*.023)}px system-ui`;ctx.fillText(`CENA ${String(i+1).padStart(2,'0')} / ${total}`,w*.42,h*.28);
  ctx.font=`800 ${Math.round(w*.042)}px system-ui`;wrapText(ctx,scene.text,w*.42,h*.40,w*.51,Math.round(w*.052),3);
  if(captionText){ctx.fillStyle='rgba(4,8,18,.76)';canvasRoundRect(ctx,w*.08,h*.79,w*.84,h*.13,14);ctx.fill();ctx.fillStyle='white';ctx.textAlign='center';ctx.font=`600 ${Math.round(w*.022)}px system-ui`;wrapText(ctx,captionText,w*.12,h*.835,w*.76,Math.round(w*.028),2)}
}
function wrapText(ctx,text,x,y,maxWidth,lineHeight,maxLines){
  const words=text.split(/\s+/);let line='',lines=0;
  for(const word of words){const test=line?line+' '+word:word;if(ctx.measureText(test).width>maxWidth&&line){ctx.fillText(line,x,y+lines*lineHeight);line=word;lines++;if(lines>=maxLines-1)break}else line=test}
  if(lines<maxLines)ctx.fillText(line+(lines>=maxLines-1?'…':''),x,y+lines*lineHeight);
}
$('renderVideo').addEventListener('click',async()=>{
  if(renderBusy)return;if(!scenes.length){alert('Primeiro organize sua história em cenas.');return}
  if(window.AndroidVideo && typeof AndroidVideo.startEpisode === 'function'){
    startNativeEpisode();
    return;
  }
  if(!window.MediaRecorder||!HTMLCanvasElement.prototype.captureStream){alert('Seu navegador não oferece gravação de vídeo por canvas.');return}
  renderBusy=true;$('renderVideo').disabled=true;$('progressArea').hidden=false;$('exportResult').hidden=true;
  const quality=Number($('videoQuality').value),w=quality===720?1280:854,h=quality===720?720:480;
  const canvas=document.createElement('canvas');canvas.width=w;canvas.height=h;const ctx=canvas.getContext('2d');
  const stream=canvas.captureStream(24);let mime='video/webm;codecs=vp9';if(!MediaRecorder.isTypeSupported(mime))mime='video/webm';
  let recorder;
  try{recorder=new MediaRecorder(stream,{mimeType:mime,videoBitsPerSecond:quality===720?3500000:1800000})}
  catch(e){stream.getTracks().forEach(track=>track.stop());finishError('Não foi possível iniciar a gravação neste navegador.');return}
  const chunks=[];
  let renderFailed=false;
  recorder.ondataavailable=e=>{if(e.data.size)chunks.push(e.data)};
  recorder.onstop=()=>{
    if(renderFailed){stream.getTracks().forEach(track=>track.stop());return}
    const blob=new Blob(chunks,{type:'video/webm'});const url=URL.createObjectURL(blob);const a=document.createElement('a');a.href=url;a.download=(($('episodeTitle').value.trim()||'meu-episodio').replace(/[^\w\-]+/g,'-'))+'.webm';a.textContent='Baixar vídeo WebM';$('exportResult').innerHTML='<strong>Vídeo renderizado!</strong><br>O arquivo foi criado localmente. Toque no link para salvar.';$('exportResult').appendChild(a);$('exportResult').hidden=false;$('progressText').textContent='Renderização concluída';$('progressPercent').textContent='100%';$('progressBar').classList.remove('indeterminate');$('progressBar').style.width='100%';stream.getTracks().forEach(t=>t.stop());renderBusy=false;$('renderVideo').disabled=false;
  };
  recorder.onerror=()=>{
    renderFailed=true;
    finishError('O navegador encontrou um erro durante a gravação.');
    try{if(recorder.state!=='inactive')recorder.stop()}catch(_){}
    stream.getTracks().forEach(track=>track.stop());
  };
  try{recorder.start(500)}catch(e){stream.getTracks().forEach(track=>track.stop());finishError('Não foi possível iniciar a gravação neste navegador.');return}
  const fallbackSeconds=Math.max(2,Number($('sceneSeconds').value)||2);
  const sceneDurations=scenes.map(scene=>Math.max(1000,Number(scene.durationMs)||fallbackSeconds*1000));
  const totalMs=sceneDurations.reduce((sum,value)=>sum+value,0);
  const start=performance.now();let lastScene=-1;
  function frame(now){
    if(!renderBusy)return;
    const elapsed=Math.min(totalMs,now-start);
    let cursor=0,idx=sceneDurations.length-1,sceneTimeMs=0;
    for(let n=0;n<sceneDurations.length;n++){
      if(elapsed<cursor+sceneDurations[n]||n===sceneDurations.length-1){idx=n;sceneTimeMs=Math.max(0,elapsed-cursor);break;}
      cursor+=sceneDurations[n];
    }
    if(idx!==lastScene){lastScene=idx;$('progressText').textContent=`Renderizando cena ${idx+1} de ${scenes.length}`}
    const segment=activeSceneSegment(scenes[idx],sceneTimeMs);
    const captionText=$('burnCaptions').checked?(segment?.text||''):'';
    drawFrame(ctx,w,h,scenes[idx],idx,scenes.length,captionText,characterForSegment(segment));
    const pct=Math.min(99,Math.floor(elapsed/totalMs*100));$('progressPercent').textContent=pct+'%';$('progressBar').style.width=pct+'%';
    if(now-start>=totalMs){recorder.stop();return;}
    requestAnimationFrame(frame);
  }
  requestAnimationFrame(frame);
});
function finishError(msg){renderBusy=false;$('renderVideo').disabled=false;$('progressText').textContent=msg;$('progressPercent').textContent='';}
if('serviceWorker' in navigator && location.protocol.startsWith('http'))navigator.serviceWorker.register('./sw.js').catch(()=>{});

$('episodeTitle').addEventListener('input',scheduleSave);
document.addEventListener('visibilitychange',()=>{
  if(document.visibilityState==='hidden'&&!renderBusy){clearTimeout(saveTimer);saveProject();}
});
window.addEventListener('pagehide',()=>{
  if(!renderBusy){clearTimeout(saveTimer);saveProject();}
});
restoreProject();

async function startNativeEpisode(){
  renderBusy=true;$('renderVideo').disabled=true;$('progressArea').hidden=false;$('exportResult').hidden=true;
  clearTimeout(saveTimer);
  await saveProject();
  $('progressText').textContent='Enviando episódio ao motor Android…';$('progressPercent').textContent='0%';$('progressBar').classList.remove('indeterminate');$('progressBar').style.width='0%';
  try{
    const payload={title:$('episodeTitle').value.trim()||'Meu episódio',scenes,characters,
      secondsPerScene:Number($('sceneSeconds').value),height:Number($('videoQuality').value),
      visualModelId:$('imageStyle')?.value||'anime_cetus_v2',
      captions:$('burnCaptions').checked};
    const serializedPayload=JSON.stringify(payload);
    const payloadBytes=new TextEncoder().encode(serializedPayload).length;
    if(payloadBytes>24*1024*1024)throw new Error('O roteiro excede o limite seguro de 24 MB.');
    // NativeVideoBridge grava o JSON em arquivo privado antes de criar o WorkManager Data.
    const result=JSON.parse(AndroidVideo.startEpisode(serializedPayload));
    if(!result.ok)throw new Error(result.error||'Não foi possível iniciar o motor nativo');
    const workId=result.workId;
    $('progressText').textContent='Renderização nativa iniciada';
    const poll=()=>{
      let status;
      try{status=JSON.parse(AndroidVideo.getStatus(workId))}catch(e){status={state:'ERROR',error:String(e)}}
      const pct=Number(status.percent||0);
      const indeterminate=status.indeterminate===true;
      $('progressPercent').textContent=indeterminate?'…':pct+'%';
      $('progressBar').classList.toggle('indeterminate',indeterminate);
      $('progressBar').style.width=indeterminate?'36%':pct+'%';
      if(status.message)$('progressText').textContent=status.message;
      if(status.state==='SUCCEEDED'){
        $('progressText').textContent='MP4 salvo na galeria do Android';$('progressPercent').textContent='100%';$('progressBar').classList.remove('indeterminate');$('progressBar').style.width='100%';
        $('exportResult').innerHTML='<strong>MP4 criado pelo motor nativo Android com vídeo e áudio local.</strong><br>O arquivo está na pasta Filmes/HistoriaParaVideoTotal.';
        const open=document.createElement('button');open.className='btn primary';open.textContent='Abrir vídeo';open.style.marginTop='10px';
        open.onclick=()=>AndroidVideo.openVideo(status.uri);$('exportResult').appendChild(open);$('exportResult').hidden=false;
        renderBusy=false;$('renderVideo').disabled=false;return;
      }
      if(['FAILED','CANCELLED','ERROR','NOT_FOUND'].includes(status.state)){
        $('progressBar').classList.remove('indeterminate');
        const lastStage=status.stage||status.message||'etapa não informada';
        const detail=status.error||('O Android encerrou a tarefa sem registrar uma exceção. Última etapa: '+lastStage+'. Tentativas: '+(status.runAttemptCount??'não informado')+'. Isso pode indicar encerramento do processo pelo Android por falta de memória ou interrupção do sistema. O código agora registra a etapa e preserva o diagnóstico para a próxima tentativa.');
        $('progressText').textContent='Falha ('+status.state+'): '+detail;renderBusy=false;$('renderVideo').disabled=false;return;
      }
      window.setTimeout(poll,1200);
    };
    window.setTimeout(poll,700);
  }catch(e){
    $('progressBar').classList.remove('indeterminate');$('progressText').textContent='Erro no motor Android: '+e.message;renderBusy=false;$('renderVideo').disabled=false;
  }
}


/* Integrated model installer: downloads run in Android WorkManager and are stored outside RAM. */
const HVT_MODEL_IDS=['audio_piper_miro_high','dreamcore_dreamlike_v1','realistic_majicmix_v5','anime_cetus_v2'];
const modelPollers=new Map();
function updateModelCard(id,status,installed){
  const state=$('model-state-'+id),install=document.querySelector('[data-model-install="'+id+'"]'),remove=document.querySelector('[data-model-delete="'+id+'"]'),progress=$('model-progress-'+id);
  if(!state||!install||!remove||!progress)return;
  const workState=String(status?.state||''),pct=Math.max(0,Math.min(100,Number(status?.percent)||0));
  if(installed){state.textContent='Modelo instalado';install.hidden=true;remove.hidden=false;progress.hidden=true;if(id==='audio_piper_miro_high'&&typeof loadNativeVoices==='function')loadNativeVoices();return;}
  if(['ENQUEUED','RUNNING','BLOCKED'].includes(workState)){
    state.textContent=workState==='RUNNING'?'Baixando…':'Na fila';install.disabled=true;install.textContent='Baixando';remove.hidden=true;progress.hidden=false;
    $('model-message-'+id).textContent=status?.message||'Baixando arquivo…';$('model-percent-'+id).textContent=pct+'%';$('model-bar-'+id).style.width=pct+'%';return;
  }
  if(workState==='FAILED'){
    state.textContent='Falha no download';install.disabled=false;install.hidden=false;install.textContent='Tentar novamente';remove.hidden=true;progress.hidden=false;
    $('model-message-'+id).textContent=status?.error||'Não foi possível concluir o download';$('model-percent-'+id).textContent='';return;
  }
  state.textContent=workState==='CANCELLED'?'Download cancelado':'Não instalado';
  install.disabled=false;install.hidden=false;install.textContent='Instalar';remove.hidden=true;progress.hidden=true;
}
function getInstalledModelMap(){try{return JSON.parse(AndroidVideo.getInstalledModels()||'{}')}catch(_){return {}}}
function refreshModelManager(){
  if(!window.AndroidVideo||typeof AndroidVideo.getModelStatus!=='function'){
    HVT_MODEL_IDS.forEach(id=>{const state=$('model-state-'+id);if(state)state.textContent='Instalação disponível no APK Android';});return;
  }
  let installed={};try{installed=getInstalledModelMap()}catch(_){}
  for(const id of HVT_MODEL_IDS){
    try{const status=JSON.parse(AndroidVideo.getModelStatus(id)||'{}');updateModelCard(id,status,installed[id]===true);if(['ENQUEUED','RUNNING','BLOCKED'].includes(status.state))startModelPolling(id);}
    catch(_){updateModelCard(id,{},installed[id]===true)}
  }
}
function startModelPolling(id){
  if(modelPollers.has(id))return;
  const poll=()=>{
    if(!window.AndroidVideo||typeof AndroidVideo.getModelStatus!=='function'){modelPollers.delete(id);return;}
    let status={};try{status=JSON.parse(AndroidVideo.getModelStatus(id)||'{}')}catch(_){}
    const installed=getInstalledModelMap();updateModelCard(id,status,installed[id]===true);
    if(['ENQUEUED','RUNNING','BLOCKED'].includes(status.state))modelPollers.set(id,window.setTimeout(poll,1200));
    else modelPollers.delete(id);
  };
  modelPollers.set(id,window.setTimeout(poll,700));
}

/* Primeira configuração: fila persistente, um modelo por vez e somente pela rede Wi-Fi. */
const HVT_SETUP_QUEUE_KEY='hvt-model-setup-queue-v1';
let modelSetupRunning=false;
function readModelSetupQueue(){
  try{const value=JSON.parse(localStorage.getItem(HVT_SETUP_QUEUE_KEY)||'[]');return Array.isArray(value)?value.filter(id=>HVT_MODEL_IDS.includes(id)):[];}
  catch(_){return [];}
}
function saveModelSetupQueue(queue){
  try{if(queue.length)localStorage.setItem(HVT_SETUP_QUEUE_KEY,JSON.stringify(queue));else localStorage.removeItem(HVT_SETUP_QUEUE_KEY);}catch(_){}
}
function waitForModelInstall(id){
  return new Promise((resolve,reject)=>{
    const poll=()=>{
      let status={};try{status=JSON.parse(AndroidVideo.getModelStatus(id)||'{}')}catch(e){reject(new Error('Não foi possível consultar o download de '+id));return;}
      const installed=getInstalledModelMap()[id]===true;
      updateModelCard(id,status,installed);
      if(installed||status.state==='SUCCEEDED'){resolve();return;}
      if(['FAILED','CANCELLED','ERROR'].includes(status.state)){
        reject(new Error(status.error||'Falha ao instalar '+id));return;
      }
      window.setTimeout(poll,1400);
    };
    poll();
  });
}
async function runModelSetup(initialQueue){
  if(modelSetupRunning||!window.AndroidVideo||typeof AndroidVideo.startModelDownload!=='function')return;
  let queue=Array.isArray(initialQueue)?initialQueue.slice():readModelSetupQueue();
  queue=queue.filter(id=>HVT_MODEL_IDS.includes(id));
  if(!queue.length)return;
  modelSetupRunning=true;saveModelSetupQueue(queue);
  const button=$('setupModels'),status=$('modelSetupStatus');
  if(button){button.disabled=true;button.textContent='Instalando modelos…';}
  try{
    while(queue.length){
      const id=queue[0];
      if(getInstalledModelMap()[id]!==true){
        let current={};try{current=JSON.parse(AndroidVideo.getModelStatus(id)||'{}')}catch(_){}
        if(!['ENQUEUED','RUNNING','BLOCKED'].includes(current.state)){
          const started=JSON.parse(AndroidVideo.startModelDownload(id)||'{}');
          if(!started.ok)throw new Error(started.error||'Não foi possível iniciar '+id);
        }
        if(status)status.textContent='Instalando '+id+' · um arquivo por vez';
        await waitForModelInstall(id);
      }
      queue.shift();saveModelSetupQueue(queue);
    }
    if(status)status.textContent='Modelos baixados e instalados.';
    if(button){button.textContent='Modelos instalados';}
  }catch(error){
    if(status)status.textContent='Instalação pausada: '+(error.message||'verifique o espaço livre e a conexão Wi-Fi');
    if(button){button.disabled=false;button.textContent='Retomar instalação dos modelos';}
    alert('A instalação foi pausada. '+(error.message||'Verifique o espaço livre e a conexão Wi-Fi.')+' Seus projetos salvos não foram alterados.');
  }finally{
    modelSetupRunning=false;
    if(button&&button.textContent==='Instalando modelos…'){button.disabled=false;button.textContent='Baixar e instalar modelos automaticamente';}
  }
}
$('setupModels')?.addEventListener('click',()=>{
  const existing=readModelSetupQueue();
  const queue=existing.length?existing:HVT_MODEL_IDS.filter(id=>getInstalledModelMap()[id]!==true);
  if(!queue.length){$('modelSetupStatus').textContent='Todos os modelos listados já estão instalados.';return;}
  if(!confirm('O aplicativo vai baixar os modelos de imagem e o Piper Miro High, um de cada vez, usando somente Wi-Fi. Os modelos visuais ocupam vários GB. Se faltar espaço, a fila será pausada sem apagar suas histórias ou personagens. Deseja continuar?'))return;
  runModelSetup(queue);
});
function resumeModelSetup(){
  const queue=readModelSetupQueue();
  if(queue.length&&window.AndroidVideo&&typeof AndroidVideo.startModelDownload==='function')runModelSetup(queue);
}
function offerInitialModelSetup(){
  if(!window.AndroidVideo||typeof AndroidVideo.getInstalledModels!=='function')return;
  try{
    if(localStorage.getItem('hvt-model-setup-prompted-v1')==='1')return;
    localStorage.setItem('hvt-model-setup-prompted-v1','1');
  }catch(_){return;}
  const installed=getInstalledModelMap();
  if(HVT_MODEL_IDS.every(id=>installed[id]===true))return;
  window.setTimeout(()=>{
    if(confirm('Bem-vindo ao História para Vídeo Total. Deseja baixar automaticamente os modelos de imagem e o Piper Miro High? O download usa somente Wi-Fi, ocupa vários GB e pode ser retomado depois. Se faltar espaço, nada será apagado dos seus projetos.')){
      runModelSetup(HVT_MODEL_IDS.filter(id=>getInstalledModelMap()[id]!==true));
    }
  },1200);
}

document.querySelectorAll('[data-model-install]').forEach(button=>button.addEventListener('click',()=>{
  const id=button.dataset.modelInstall;
  if(!window.AndroidVideo||typeof AndroidVideo.startModelDownload!=='function'){alert('A instalação de modelos está disponível na versão APK Android.');return;}
  if(!confirm('Baixar este arquivo pela internet e armazená-lo no espaço privado do aplicativo? O aplicativo verificará o espaço livre antes de começar.'))return;
  try{const result=JSON.parse(AndroidVideo.startModelDownload(id)||'{}');if(!result.ok)throw new Error(result.error||'Não foi possível iniciar o download.');button.disabled=true;button.textContent='Preparando…';startModelPolling(id);}
  catch(error){alert(error.message||'Falha ao iniciar a instalação.');button.disabled=false;}
}));
document.querySelectorAll('[data-model-delete]').forEach(button=>button.addEventListener('click',()=>{
  const id=button.dataset.modelDelete;
  if(!confirm('Remover somente o arquivo deste modelo? Suas histórias, cenas e personagens continuarão salvos.'))return;
  try{const result=JSON.parse(AndroidVideo.deleteModel(id)||'{}');if(!result.ok)throw new Error(result.error||'Não foi possível remover o arquivo.');refreshModelManager();}
  catch(error){alert(error.message||'Falha ao remover o modelo.');}
}));
document.querySelector('[data-tab="models"]')?.addEventListener('click',refreshModelManager);
refreshModelManager();
resumeModelSetup();
offerInitialModelSetup();
