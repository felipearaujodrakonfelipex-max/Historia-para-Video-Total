const fs = require('fs');
const vm = require('vm');
const path = require('path');
const source = fs.readFileSync(path.join(__dirname, '..', 'story-parser.js'), 'utf8');
const context = { window: {}, globalThis: {} };
vm.runInNewContext(source, context);
const parser = context.window.HVTStoryParser;
const assert = (condition, message) => { if (!condition) throw new Error(message); };

const result = parser.parse(
  'A chuva começou.\nFelipe De Souza: Vamos começar!\nNaruto: Estou pronto.\nA equipe seguiu em frente.\n\nMaria Da Silva: Cheguei!',
  [{ name: 'Felipe De Souza', description: 'Personagem salvo', color: '#123456', voice: 'pt-BR' }]
);
assert(result.scenes.length === 2, 'parágrafos separados devem gerar cenas');
assert(result.scenes[0].segments.length === 4, 'cada narração e diálogo deve ser preservado em segmentos');
assert(result.scenes[0].segments[0].type === 'narration', 'narração inicial deve permanecer primeiro');
assert(result.scenes[0].segments[1].character === 'Felipe De Souza', 'sobrenome com De deve ser aceito');
assert(result.scenes[0].segments[2].character === 'Naruto', 'diálogo seguinte deve permanecer na ordem');
assert(result.scenes[0].segments[3].type === 'narration', 'narração final deve permanecer depois dos diálogos');
assert(result.scenes[0].segments[0].startMs < result.scenes[0].segments[1].startMs, 'horários devem respeitar a ordem do texto');
assert(result.scenes[0].segments[3].startMs > result.scenes[0].segments[2].startMs, 'narração após diálogo deve ter timestamp posterior');
assert(result.scenes[0].durationMs >= result.scenes[0].segments[3].startMs + result.scenes[0].segments[3].durationMs, 'duração deve cobrir o último segmento');
assert(result.scenes[0].dialogues.length === 2, 'lista compatível de diálogos deve continuar disponível');
assert(result.scenes[0].narration.includes('A chuva começou'), 'campo legado de narração deve continuar disponível');
assert(result.characters.some(c => c.name === 'Felipe De Souza'), 'personagem salvo deve ser preservado');
assert(parser.validSpeaker('Maria Da Silva'), 'nome brasileiro com Da deve ser aceito');
assert(parser.validSpeaker('João Dos Santos'), 'nome brasileiro com Dos deve ser aceito');
assert(parser.validSpeaker("D'Ávila"), 'sobrenome com apóstrofo deve ser aceito');
assert(!parser.validSpeaker('Cena 1'), 'Cena 1 não pode virar personagem');
assert(!parser.validSpeaker('Nota'), 'Nota não pode virar personagem');
assert(!parser.validSpeaker('Depois'), 'marcador de frase não pode virar personagem');

const oneParagraph = parser.parse('Felipe: Primeiro diálogo.\nA equipe atravessou a ponte.\nNaruto: Estou vendo a cidade.');
assert(oneParagraph.scenes.length === 1, 'linhas sem linha em branco devem permanecer na mesma cena');
assert(oneParagraph.scenes[0].segments.length === 3, 'ordem das linhas em parágrafo único deve ser preservada');
assert(oneParagraph.scenes[0].segments[0].type === 'dialogue', 'primeira fala deve ser diálogo');
assert(oneParagraph.scenes[0].segments[1].type === 'narration', 'texto entre falas deve ser narração');
assert(oneParagraph.scenes[0].segments[2].character === 'Naruto', 'última fala deve permanecer em terceiro lugar');

const longSpeech = 'palavra '.repeat(1000);
assert(parser.splitSpeechText(longSpeech).every(chunk => chunk.length <= 3500), 'falas longas devem ser divididas abaixo do limite seguro do TTS');
assert(parser.splitSpeechText(longSpeech).join(' ').replace(/\\s+/g, ' ').trim() === longSpeech.trim(), 'dividir fala longa não pode perder palavras');
assert(parser.estimateSpeechMs(longSpeech) >= Math.ceil(1000 / 1.8 * 1000) + parser.splitSpeechText(longSpeech).length * 900, 'estimativa deve reservar tempo para cada bloco TTS');
const empty = parser.parse('   ');
assert(empty.scenes.length === 0, 'texto vazio não pode criar cena fantasma');
console.log('PASS | parser: ordem, timestamps, nomes completos, compatibilidade e parágrafo único');
