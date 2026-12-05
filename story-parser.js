(function (global) {
  'use strict';
  const RESERVED = /^(?:cena(?:\s+\d+)?|nota|observa[cç][aã]o|narra[cç][aã]o|narrador(?:a)?|roteiro|cap[ií]tulo|parte|in[ií]cio|fim)$/i;
  const STARTERS = new Set(['a','o','as','os','um','uma','depois','então','entao','mas','quando','enquanto','agora','logo','assim','ele','ela','eles','elas','eu','você','voce','nós','nos','isso','isto','aquilo']);
  function normalizeName(value) { return String(value || '').normalize('NFC').trim().replace(/\s+/g, ' '); }
  function validSpeaker(value) {
    const name = normalizeName(value);
    if (!name || name.length > 64 || RESERVED.test(name)) return false;
    const words = name.split(' ');
    if (words.length > 5 || STARTERS.has(words[0].toLocaleLowerCase('pt-BR'))) return false;
    return /^[\p{L}][\p{L}\p{M}'’-]*(?:\s+[\p{L}][\p{L}\p{M}'’-]*)*$/u.test(name);
  }
  function splitSpeechText(text, maxChars = 3500) {
    const limit = Math.max(1, maxChars);
    const chunks = [];
    let current = '';
    for (const word of String(text || '').trim().split(/\\s+/).filter(Boolean)) {
      if (word.length > limit) {
        if (current) { chunks.push(current); current = ''; }
        for (let offset = 0; offset < word.length; offset += limit) chunks.push(word.slice(offset, offset + limit));
      } else if (!current) {
        current = word;
      } else if ((current + ' ' + word).length <= limit) {
        current += ' ' + word;
      } else {
        chunks.push(current);
        current = word;
      }
    }
    if (current) chunks.push(current);
    return chunks;
  }
  function estimateSpeechMs(text) {
    const clean = String(text || '').trim();
    const words = clean.split(/\\s+/).filter(Boolean).length;
    const chunks = Math.max(1, splitSpeechText(clean).length);
    return Math.max(900, Math.ceil(words / 1.8 * 1000) + chunks * 900);
  }
  function parse(raw, existingCharacters, voices) {
    const source = String(raw || '').replace(/\r\n?/g, '\n').trim();
    const existing = Array.isArray(existingCharacters) ? existingCharacters : [];
    const availableVoices = Array.isArray(voices) ? voices : [];
    const roster = new Map();
    const palette = ['#7c8cff','#ff8caa','#65cdbb','#f0b45c','#a78bfa','#5bc0eb','#e879a8','#8bcf78'];
    function addCharacter(name, details) {
      const clean = normalizeName(name);
      if (!validSpeaker(clean)) return null;
      const key = clean.toLocaleLowerCase('pt-BR');
      if (roster.has(key)) return roster.get(key);
      const sourceDetails = details || {};
      const index = roster.size;
      const color = /^#[0-9a-f]{6}$/i.test(String(sourceDetails.color || '')) ? sourceDetails.color : palette[index % palette.length];
      const voice = String(sourceDetails.voice || (availableVoices.length ? availableVoices[index % availableVoices.length].name || '' : ''));
      const item = { name: clean, description: String(sourceDetails.description || 'Personagem identificado no roteiro.'), color, voice };
      roster.set(key, item);
      return item;
    }
    existing.forEach(item => { if (item && typeof item === 'object') addCharacter(item.name, item); });
    const paragraphs = source.split(/\n\s*\n/).map(x => x.trim()).filter(Boolean);
    const chunks = paragraphs.length ? paragraphs : (source ? [source] : []);
    const scenes = chunks.map((chunk, sceneIndex) => {
      const lines = chunk.split(/\n+/).map(x => x.trim()).filter(Boolean);
      const dialogues = [], segments = [], narrationLines = [];
      let cursor = 0;
      for (const line of lines) {
        const match = line.match(/^([^:：]{1,64})[:：]\s*(.+)$/u);
        if (match && validSpeaker(match[1])) {
          const speaker = normalizeName(match[1]), speech = match[2].trim();
          addCharacter(speaker);
          const durationMs = estimateSpeechMs(speech);
          segments.push({ type: 'dialogue', character: speaker, text: speech, startMs: cursor, durationMs });
          dialogues.push({ character: speaker, text: speech, startMs: cursor, durationMs });
          cursor += durationMs + 250;
        } else {
          const durationMs = estimateSpeechMs(line);
          segments.push({ type: 'narration', text: line, startMs: cursor, durationMs });
          narrationLines.push(line);
          cursor += durationMs + 250;
        }
      }
      return { text: chunk, title: 'Cena ' + String(sceneIndex + 1).padStart(2, '0'), segments, dialogues,
        narration: narrationLines.join(' ').trim(), durationMs: Math.max(cursor, 1000) };
    });
    return { scenes, characters: Array.from(roster.values()) };
  }
  global.HVTStoryParser = { parse, estimateSpeechMs, splitSpeechText, validSpeaker };
})(typeof window !== 'undefined' ? window : globalThis);
