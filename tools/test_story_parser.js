const fs = require('fs');
const vm = require('vm');
const source = fs.readFileSync(require('path').join(__dirname, '..', 'story-parser.js'), 'utf8');
const context = { window: {}, globalThis: {} };
vm.runInNewContext(source, context);
const parser = context.window.HVTStoryParser;
const result = parser.parse(`A chuva começou ao amanhecer.
Felipe: Precisamos encontrar a saída!
Naruto: Eu vou com você.

A jornada finalmente começou.
Felipe: Então vamos!`);
const assert = (condition, message) => { if (!condition) throw new Error(message); };
assert(result.scenes.length === 2, 'deve separar dois parágrafos em duas cenas');
assert(result.characters.length === 2, 'deve identificar dois personagens');
assert(result.scenes[0].dialogues.length === 2, 'deve extrair duas falas');
assert(result.scenes[0].narration.includes('A chuva começou'), 'deve preservar narração');
assert(result.scenes[1].dialogues[0].character === 'Felipe', 'deve associar a fala ao personagem');
assert(result.scenes[0].dialogues[1].startMs > result.scenes[0].dialogues[0].startMs, 'deve escalonar falas na timeline');
console.log('PASS | parser automático: cenas, personagens, diálogos, narração e horários');
