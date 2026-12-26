// Run with node tools/test_editing.js. Minimal DOM for selection and sheet navigation.
const assert = require('node:assert/strict');
const fs = require('node:fs');
const vm = require('node:vm');
let active, selected, sheet, notifications = 0;
const fields = ['слово и слово', '  слово  ', '=SUM(B1:B2)'].map((textContent, i) => ({
  textContent, isContentEditable: true,
  closest: () => ({dataset: {idx: String(i)}}),
  focus() { active = this; },
  scrollIntoView() {}
}));
const context = {
  window: {
    AndroidDoc: {onEdited() { notifications++; }},
    getSelection: () => ({removeAllRanges() {}, addRange(range) { selected = range; }})
  },
  document: {
    addEventListener() {},
    querySelectorAll: () => fields,
    createTreeWalker(root) {
      let index = 0;
      const split = [root.textContent.slice(0, 3), root.textContent.slice(3)];
      return { nextNode() {
        const pos = index++;
        return pos < 2 ? {length: split[pos].length, offset: pos * 3} : null;
      }};
    },
    createRange: () => ({
      setStart(node, pos) { this.start = node.offset + pos; },
      setEnd(node, pos) { this.end = node.offset + pos; }
    }),
    execCommand(cmd, _, value) {
      active.textContent = active.textContent.slice(0, selected.start)
        + (cmd === 'delete' ? '' : value) + active.textContent.slice(selected.end);
      return true;
    }
  },
  NodeFilter: {SHOW_TEXT: 4},
  enterEdit() {},
  collect: () => JSON.stringify(fields.map(f => f.textContent)),
  showSheet(i) { sheet = i; }
};
vm.runInNewContext(fs.readFileSync(__dirname + '/../app/src/main/assets/editing.js', 'utf8'), context);
const tools = context.window.editorTools;
tools.begin();
assert.equal(tools.edits(), '');
assert.equal(tools.find('слово', null), '');
assert.equal(selected.end, 5);
tools.find('слово', null);
assert.equal(selected.start, 8);
tools.find('слово', null);
assert.equal(sheet, 1);
tools.find('слово', 'текст');
assert.equal(fields[1].textContent, '  текст  ');
tools.find('слово', '');
assert.equal(sheet, 0);
assert.equal(fields[0].textContent, ' и слово');
assert.equal(notifications, 1);
assert.equal(JSON.parse(tools.edits())[2], '=SUM(B1:B2)');
assert.equal(tools.find('нет', null), 'Ничего не найдено');
console.log('Editing tests passed');
