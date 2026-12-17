import { readFileSync } from 'node:fs';
import assert from 'node:assert/strict';
import vm from 'node:vm';

const source = readFileSync(new URL('./mobile-extra.js', import.meta.url), 'utf8');
assert.equal(source, readFileSync(new URL('../app-shell/app/src/main/assets/mobile-extra.js', import.meta.url), 'utf8'));
const start = source.indexOf('function currentModelName()');
const code = source.slice(start, source.indexOf('function buildMap()', start));
for (const [label, title, expected] of [
    ['选择模型，当前 WB Lite，推理等级 高', 'WB Lite · 高', 'WB Lite'],
    ['选择模型，当前 GLM 5.4', '', 'GLM 5.4'],
    ['Select model, current WB Lite, reasoning effort high', 'WB Lite · High', 'WB Lite'],
    ['Select model, current GLM 5.4', 'GLM 5.4', 'GLM 5.4'],
    ['选择模型', '', '']
]) {
    const document = { querySelector(selector) {
        if (!selector.includes(label.startsWith('选择') ? '选择模型' : 'Select model')) return null;
        return { getAttribute: key => key === 'title' ? title : label };
    }};
    assert.equal(vm.runInNewContext(code + '\ncurrentModelName()', { document }), expected, label);
}
console.log('model labels and packaged copy OK');
