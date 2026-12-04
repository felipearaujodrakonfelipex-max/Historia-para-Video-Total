(function(global){
  function estimateSpeechMs(text){
    const words=String(text||'').trim().split(/\s+/).filter(Boolean).length;
    return Math.max(900,Math.ceil(words/1.8*1000)+900);
  }
  function parse(raw, existingCharacters=[], voices=[]){
    const paragraphs=String(raw||'').trim().split(/\n\s*\n/).map(x=>x.trim()).filter(Boolean);
    const chunks=paragraphs.length>1?paragraphs:(String(raw||'').match(/[^.!?]+[.!?]+|[^.!?]+$/g)||[String(raw||'')]);
    const roster=new Map(existingCharacters.map(c=>[String(c.name||'').toLowerCase(),{...c}]));
    const scenes=chunks.map((chunk,i)=>{
      const lines=chunk.split(/\n+/).map(x=>x.trim()).filter(Boolean);
      const dialogues=[]; const narration=[]; let cursor=0;
      for(const line of lines){
        const match=line.match(/^([\p{L}][\p{L}\p{N} _.-]{0,30}):\s*(.+)$/u);
        if(match){
          const speaker=match[1].trim(); const speech=match[2].trim(); const key=speaker.toLowerCase();
          if(!roster.has(key)){
            const voice=voices.length?voices[roster.size%voices.length].name:'';
            roster.set(key,{name:speaker,description:'Personagem identificado automaticamente no roteiro.',color:['#7c8cff','#ff8caa','#65cdbb','#f0b45c'][roster.size%4],voice});
          }
          dialogues.push({character:speaker,text:speech,startMs:cursor}); cursor+=estimateSpeechMs(speech)+350;
        }else narration.push(line);
      }
      const narrative=narration.join(' ').trim();
      return {text:chunk.trim(),title:`Cena ${String(i+1).padStart(2,'0')}`,dialogues,narration:narrative,durationMs:Math.max(cursor,narrative?estimateSpeechMs(narrative):0)};
    });
    return {scenes,characters:Array.from(roster.values())};
  }
  global.HVTStoryParser={parse,estimateSpeechMs};
})(typeof window!=='undefined'?window:globalThis);
