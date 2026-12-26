// The same commands operate on paragraphs, table cells and slide text.
(() => {
  let initial;
  let previous;
  let dirty = false;
  function changed() {
    previous = null;
    if (!dirty) {
      dirty = true;
      window.AndroidDoc.onEdited();
    }
  }
  document.addEventListener('input', event => {
    if (event.target.isContentEditable) changed();
  });

  function select(root, start, end) {
    const walker = document.createTreeWalker(root, NodeFilter.SHOW_TEXT);
    const range = document.createRange();
    let offset = 0;
    for (let node = walker.nextNode(); node; node = walker.nextNode()) {
      const next = offset + node.length;
      if (offset <= start && start < next) range.setStart(node, start - offset);
      if (offset < end && end <= next) {
        range.setEnd(node, end - offset);
        root.focus();
        const selection = window.getSelection();
        selection.removeAllRanges();
        selection.addRange(range);
        root.scrollIntoView({block: 'center', inline: 'center'});
        return;
      }
      offset = next;
    }
  }

  window.editorTools = {
    begin() {
      enterEdit();
      previous = null;
      initial = collect();
      dirty = false;
    },
    edits() {
      const value = collect();
      return initial === value ? '' : value;
    },
    find(query, replacement) {
      const fields = Array.from(document.querySelectorAll(
        '.edit-sheet .p, .edit-sheet .tbl td, .sheet .grid td, .slide .para'
      )).filter(el => el.isContentEditable);
      const replace = replacement !== null;
      const last = previous && previous.query === query ? fields.indexOf(previous.root) : -1;
      const first = last < 0 ? 0 : last;
      for (let i = 0; i < fields.length + (last >= 0 ? 1 : 0); i++) {
        const root = fields[(first + i) % fields.length];
        const from = i === 0 && last >= 0
          ? (replace && previous.selected ? previous.start : previous.end) : 0;
        const start = root.textContent.indexOf(query, from);
        if (start < 0) continue;
        const sheet = root.closest('.sheet[data-idx]');
        if (sheet) showSheet(Number(sheet.dataset.idx));
        select(root, start, start + query.length);
        if (replace) {
          const ok = replacement.length ? document.execCommand('insertText', false, replacement)
                                        : document.execCommand('delete', false);
          if (!ok) return 'Не удалось заменить выделение';
          changed();
        }
        previous = {root, query, start, selected: !replace,
                    end: start + (replace ? replacement : query).length};
        return '';
      }
      return 'Ничего не найдено';
    }
  };
})();
