'use strict';

function updateTextNode(text, value) {
  if (text.data === value) return;
  if (value.startsWith(text.data)) text.appendData(value.slice(text.length));
  else {
    let prefix = 0;
    while (prefix < text.length && text.data[prefix] === value[prefix]) prefix++;
    text.replaceData(prefix, text.length - prefix, value.slice(prefix));
  }
}

function updateText(element, value) {
  if (element.firstChild) updateTextNode(element.firstChild, value);
  else element.append(document.createTextNode(value));
}

const replyMarkdown = window.markdownit({html:false, linkify:true});
replyMarkdown.linkify.set({fuzzyLink:true, fuzzyEmail:false});
// A Chinese label often ends with a fullwidth colon inside the bold span, e.g. **时间：**8 点.
// Let that delimiter close a span. markdown-it still owns pairing, escapes, links and code.
replyMarkdown.inline.State = class extends replyMarkdown.inline.State {
  scanDelims(start, canSplitWord) {
    const run = super.scanDelims(start, canSplitWord);
    if (run.length === 2 && this.src[start] === '*' && this.src[start - 1] === '：' &&
        start + 2 < this.posMax && /^[\p{L}\p{N}]/u.test(this.src.slice(start + 2, start + 4))) {
      run.can_close = true;
    }
    return run;
  }
};
const replyTags = new Set('p h1 h2 h3 h4 h5 h6 ul ol li blockquote hr table thead tbody tr th td strong em s a'.split(' '));
const plainSentenceLine = /^[\p{L}\p{N}\p{M} .,?!'"，、。！？：；…‘’“”「」『』（）《》【】—]+$/u;

function sentenceRanges(text) {
  const ranges = [];
  let start = 0;
  function finish(end) {
    while (start < end && /\s/.test(text[start])) start++;
    let visibleEnd = end;
    while (visibleEnd > start && /\s/.test(text[visibleEnd - 1])) visibleEnd--;
    if (visibleEnd > start) ranges.push([start, visibleEnd]);
    start = end;
  }
  const stops = /[。！？!?….]+["'’”」』）》】）)\]]*/g;
  let match;
  while ((match = stops.exec(text))) {
    if (match[0][0] === '.') {
      const next = text[stops.lastIndex] || '';
      if (/[A-Za-z0-9]/.test(next) && match[0] === '.') continue; // decimal, hostname, initials
      const word = text.slice(Math.max(start, match.index - 18), match.index);
      if (match[0] === '.' && /(?:^|[\s(])(?:(?:[Mm]r|[Mm]rs|[Mm]s|[Dd]r|[Pp]rof|[Ss]r|[Jj]r|[Ss]t|vs|e\.g|i\.e)|[A-Z]|(?:[A-Za-z]\.)+[A-Za-z])$/.test(word)) continue;
    }
    finish(stops.lastIndex);
  }
  finish(text.length);
  return ranges;
}

// Keep links and inline code intact. Emphasis can span sentences, so reopen
// its formatting in the next bubble when a boundary falls inside it.
function proseBubbles(children) {
  const leaves = [], path = [];
  function visit(node) {
    if (node.tag === 'strong' || node.tag === 'em' || node.tag === 's') {
      path.push(node);
      node.children.forEach(visit);
      path.pop();
    } else leaves.push({node, path:path.slice(), text:typeof node === 'string' ? node : node.tag === 'br' ? '\n' : '\uFFFC'});
  }
  children.forEach(visit);
  const visible = leaves.map(leaf => leaf.text).join('');
  const result = [];
  let index = 0, offset = 0;
  for (const [start, end] of sentenceRanges(visible)) {
    const output = [];
    const active = [], containers = [output];
    while (index < leaves.length && offset < end) {
      const leaf = leaves[index], next = offset + leaf.text.length;
      if (next > start && leaf.text.length) {
        let same = 0;
        while (same < leaf.path.length && active[same] === leaf.path[same]) same++;
        active.length = same;
        containers.length = same + 1;
        for (let i = same; i < leaf.path.length; i++) {
          const copy = {...leaf.path[i], children:[]};
          containers[i].push(copy);
          active.push(leaf.path[i]);
          containers.push(copy.children);
        }
        const node = typeof leaf.node === 'string'
          ? leaf.text.slice(Math.max(0, start - offset), Math.min(end, next) - offset) : leaf.node;
        containers.at(-1).push(node);
      }
      if (next > end) break;
      offset = next;
      index++;
    }
    result.push({kind:'prose', children:output, start});
  }
  return result;
}

function lineOffsets(source) {
  const starts = [0];
  for (const match of source.matchAll(/\r\n|\r|\n/g)) starts.push(match.index + match[0].length);
  return starts;
}

function readFence(token, source, starts) {
  const fenced = token.type === 'fence';
  const firstLine = token.map[0] + Number(fenced);
  const lang = token.info.trim().split(/\s+/)[0] || 'text';
  if (fenced && token.level === 0 && source[starts[token.map[0]]] === token.markup[0]) {
    // For a flush-left fence every byte of the body is available verbatim,
    // including an unterminated whitespace-only line.
    const last = token.map[1] - 1;
    const lastText = source.slice(starts[last], starts[last + 1]).replace(/(?:\r\n|\r|\n)$/, '');
    const delimiter = /^ {0,3}(\x60+|~+)[ \t]*$/.exec(lastText);
    const closed = last >= firstLine && !!delimiter && delimiter[1].startsWith(token.markup);
    return {tag:'fence', lang, raw:source.slice(starts[firstLine] ?? source.length, closed ? starts[last] : source.length), closed};
  }
  let line = firstLine;
  // markdown-it strips quote/list indentation and normalizes EOLs. Restore
  // the original line endings for both the displayed snippet and clipboard.
  const raw = token.content.replace(/\n/g, () => {
    const end = starts[++line];
    if (end === undefined) return '';
    return source[end - 2] === '\r' && source[end - 1] === '\n' ? '\r\n' : source[end - 1];
  });
  const endLine = line + Number(!!token.content && !token.content.endsWith('\n'));
  const closed = !fenced || endLine < token.map[1];
  return {tag:'fence', lang, raw, closed};
}

function tokenTree(tokens, source, starts) {
  const root = [], parents = [root];
  function read(token) {
    const parent = parents.at(-1);
    if (token.type === 'inline') return token.children.forEach(read);
    if (token.hidden) return;
    if (token.nesting === -1) { parents.pop(); return; }
    if (token.type === 'text' || token.type === 'softbreak') {
      parent.push(token.type === 'text' ? token.content : '\n');
    } else if (token.type === 'hardbreak') parent.push({tag:'br', children:[]});
    else if (token.type === 'code_inline') parent.push({tag:'code', children:[token.content]});
    else if (token.type === 'image') {
      const alt = items => items.map(t => t.children ? alt(t.children) : t.content).join('');
      parent.push(alt(token.children));
    } else if (token.type === 'fence' || token.type === 'code_block') {
      parent.push(readFence(token, source, starts));
    } else if (replyTags.has(token.tag)) {
      const node = {tag:token.tag, children:[]};
      if (node.tag === 'a') {
        const href = token.attrGet('href') || '';
        if (/^https?:\/\/[^\s\\]+$/i.test(href)) node.href = href;
        else node.tag = 'span';
      }
      if (node.tag === 'ol') node.start = token.attrGet('start');
      if (node.tag === 'th' || node.tag === 'td') {
        const alignment = /^text-align:(left|center|right)$/.exec(token.attrGet('style') || '');
        if (alignment) node.align = alignment[1];
      }
      parent.push(node);
      if (token.nesting === 1) parents.push(node.children);
    }
  }
  tokens.forEach(read);
  return root;
}

function createCodeBlock() {
  const node = document.createElement('div');
  node.className = 'code-block';
  node.innerHTML =
    '<div class="code-head"><span class="code-lang"><span class="code-dots"><i></i><i></i><i></i></span><span class="language"></span></span>' +
    '<button class="code-copy" type="button">复制</button></div><div class="code-grid tnum">' +
    '<div class="code-gutter" aria-hidden="true"></div><pre class="code-lines"><code></code></pre></div>';
  return node;
}

function codeLineCount(node, count) {
  const previous = Number(node.dataset.lines || 0);
  if (previous === count) return;
  node.dataset.lines = String(count);
  const gutter = node.querySelector('.code-gutter');
  if (previous && previous < count) {
    const extra = Array.from({length:count - previous}, (_, i) => previous + i + 1).join('\n');
    gutter.firstChild.appendData('\n' + extra);
  } else updateText(gutter, Array.from({length:count}, (_, i) => i + 1).join('\n'));
}

function resetCodeCopy(node) {
  const copy = node.querySelector('.code-copy.copied');
  if (copy) { copy.classList.remove('copied'); copy.textContent = '复制'; }
}

function updateCodeBlock(node, block) {
  const code = node.querySelector('code');
  updateText(node.querySelector('.language'), block.lang);
  if (code.firstChild?.data === block.raw && node.dataset.closed === String(block.closed)) return;
  node.dataset.closed = String(block.closed);
  if (code.firstChild?.data !== block.raw) {
    updateText(code, block.raw);
    resetCodeCopy(node);
  }
  const lines = block.raw.split(/\r\n|\r|\n/);
  const count = Math.max(1, lines.length - Number(block.closed && lines.at(-1) === ''));
  codeLineCount(node, count);
}

function patchInline(parent, children) {
  let node = parent.firstChild;
  for (const item of children) {
    const tag = typeof item === 'string' ? '#text' : item.tag;
    const matches = tag === 'fence' ? node?.classList?.contains('code-block') : (node?.localName || node?.nodeName) === tag;
    if (!matches) {
      const fresh = tag === '#text' ? document.createTextNode('') : tag === 'fence' ? createCodeBlock() : document.createElement(tag);
      if (node) node.replaceWith(fresh); else parent.append(fresh);
      node = fresh;
    }
    if (tag === '#text') updateTextNode(node, item);
    else if (tag === 'fence') updateCodeBlock(node, item);
    else {
      for (const name of ['href','start','align']) {
        if (item[name] && node.getAttribute(name) !== item[name]) node.setAttribute(name, item[name]);
        else if (!item[name] && node.hasAttribute(name)) node.removeAttribute(name);
      }
      patchInline(node, item.children);
    }
    node = node.nextSibling;
  }
  while (node) {
    const next = node.nextSibling;
    node.remove();
    node = next;
  }
}

function writeBubble(host, nodes, index, block) {
  const isCode = block.kind === 'code';
  let node = nodes[index];
  if (!node || (node.dataset.kind === 'code') !== isCode) {
    const fresh = isCode ? createCodeBlock() : document.createElement('div');
    if (node) node.replaceWith(fresh); else host.append(fresh);
    nodes[index] = node = fresh;
  }
  const className = isCode ? 'reply-bubble code-block' : 'reply-bubble agent-answer reply-' + block.kind;
  if (node.className !== className) node.className = className;
  if (node.dataset.kind !== (isCode ? 'code' : 'text')) node.dataset.kind = isCode ? 'code' : 'text';
  if (isCode) updateCodeBlock(node, block);
  else patchInline(node, block.children);
}

function renderMessage(host, nodes, first, source, previous) {
  const append = previous?.first === first && source.startsWith(previous.source);
  const delta = append ? source.slice(previous.source.length) : '';
  let checkpoint = append ? previous.checkpoint : {offset:0, index:first};
  let index = checkpoint.index, tail = source.slice(checkpoint.offset);
  let plain = null, fence = null;
  if (append && previous.fence && !delta.includes(previous.fence.marker) && !delta.includes('\0') &&
      !(previous.source.endsWith('\r') && delta.startsWith('\n') && previous.source.length === previous.fence.bodyStart)) {
    const node = nodes[previous.fence.index], code = node.querySelector('code').firstChild;
    const joinedEol = code.data.endsWith('\r') && delta.startsWith('\n');
    code.appendData(delta);
    resetCodeCopy(node);
    codeLineCount(node, Number(node.dataset.lines) + (delta.match(/\r\n|\r|\n/g) || []).length - Number(joinedEol));
    return {...previous, source};
  }
  // On a long plain line only the last unfinished sentence needs to grow.
  // Syntax or a newline can turn the whole paragraph into a heading or list.
  if (append && previous.plain && plainSentenceLine.test(delta) &&
      !/[\p{L}\d-]\.\p{L}/u.test(source.slice(Math.max(previous.plain.offset, previous.source.length - 255))) &&
      !/^\d{1,9}\.(?: |$)/.test(source.slice(previous.plain.lineOffset, previous.plain.lineOffset + 12))) {
    if (/[\p{L}\p{N}]$/u.test(previous.source.at(-1)) && /^[\p{L}\p{M}\p{N}]+$/u.test(delta)) {
      nodes[previous.plain.index].firstChild.appendData(delta);
      return {...previous, source};
    }
    const remaining = source.slice(previous.plain.offset);
    index = previous.plain.index;
    for (const bubble of proseBubbles([remaining])) {
      plain = {index, offset:previous.plain.offset + bubble.start, lineOffset:previous.plain.lineOffset};
      writeBubble(host, nodes, index++, bubble);
    }
    return {source, first, index, checkpoint, plain, fence};
  }
  let env = {};
  let tokens = replyMarkdown.parse(tail, env);
  // A definition can resolve a reference anywhere earlier in the message.
  if (env.references && checkpoint.offset) {
    checkpoint = {offset:0, index:first};
    index = first;
    tail = source;
    env = {};
    tokens = replyMarkdown.parse(tail, env);
  }
  const starts = lineOffsets(tail), base = checkpoint.offset;
  for (let i = 0; i < tokens.length;) {
    const begin = i, opener = tokens[i++];
    if (opener.nesting) while (i < tokens.length && tokens[i++].level !== 0) {}
    const offset = starts[opener.map[0]];
    // A table can interrupt an earlier paragraph only once its separator
    // row is complete; a setext heading likewise depends on its underline.
    const boundaryLine = opener.type === 'table_open' ? opener.map[0] + 2 :
      opener.type === 'heading_open' && /^[=-]$/.test(opener.markup) ? opener.map[1] : opener.map[0] + 1;
    if (!env.references && starts[boundaryLine] !== undefined) checkpoint = {offset:base + offset, index};
    const [tree] = tokenTree(tokens.slice(begin, i), tail, starts);
    if (tree.tag === 'p') {
      const raw = tail.slice(offset);
      const simple = i === tokens.length && !env.references && tree.children.length === 1 &&
        tree.children[0] === raw && plainSentenceLine.test(raw);
      for (const block of proseBubbles(tree.children)) {
        if (simple) plain = {index, offset:base + offset + block.start, lineOffset:base + offset};
        writeBubble(host, nodes, index++, block);
      }
    } else {
      const block = tree.tag === 'fence' ? {...tree,kind:'code'} : {kind:'structure',children:[tree]};
      const bodyStart = starts[opener.map[0] + 1];
      if (i === tokens.length && opener.type === 'fence' && !tree.closed && bodyStart !== undefined &&
          tail[offset] === opener.markup[0]) fence = {index, marker:opener.markup[0], bodyStart:base + bodyStart};
      writeBubble(host, nodes, index++, block);
    }
  }
  if (env.references) checkpoint = {offset:0, index:first};
  return {source, first, index, checkpoint, plain, fence};
}

const displayedReplies = new WeakMap();

// Closing an emphasis delimiter or finishing a table may replace text with
// semantic elements. Re-anchor a selection whose original text still exists.
function selectedReplyText(host) {
  const selection = window.getSelection();
  if (!selection?.rangeCount || selection.isCollapsed) return null;
  const range = selection.getRangeAt(0);
  if (!host.contains(range.commonAncestorContainer)) return null;
  const start = range.startContainer, element = start.nodeType === 1 ? start : start.parentElement;
  const bubble = element.closest('.reply-bubble');
  const scope = bubble?.contains(range.endContainer) ? bubble : host;
  const prefix = range.cloneRange();
  prefix.selectNodeContents(scope);
  prefix.setEnd(start, range.startOffset);
  return {scope, text:range.toString(), offset:prefix.toString().length,
    backwards:selection.anchorNode === range.endContainer && selection.anchorOffset === range.endOffset};
}

function restoreReplySelection(host, saved) {
  if (!saved?.text) return;
  const selection = window.getSelection();
  if (selection.rangeCount && selection.getRangeAt(0).toString() === saved.text) return;
  const scope = host.contains(saved.scope) && saved.scope.textContent.includes(saved.text) ? saved.scope : host;
  const visible = scope.textContent;
  let start = visible.indexOf(saved.text);
  if (start < 0) return;
  for (let next = start; (next = visible.indexOf(saved.text, next + 1)) !== -1;) {
    if (Math.abs(next - saved.offset) < Math.abs(start - saved.offset)) start = next;
    if (next >= saved.offset) break;
  }
  const end = start + saved.text.length;
  const walker = document.createTreeWalker(scope, NodeFilter.SHOW_TEXT);
  let offset = 0, anchor, node;
  while ((node = walker.nextNode())) {
    const stop = offset + node.length;
    if (!anchor && start < stop) anchor = [node, start - offset];
    if (anchor && end <= stop) {
      const focus = [node, end - offset];
      if (saved.backwards) selection.setBaseAndExtent(...focus, ...anchor);
      else selection.setBaseAndExtent(...anchor, ...focus);
      return;
    }
    offset = stop;
  }
}

function renderReply(host, value, streaming = false, messageOffsets = []) {
  host.classList.toggle('streaming-reply', streaming);
  const old = displayedReplies.get(host);
  const offsets = [0];
  for (const offset of messageOffsets || []) {
    if (Number.isInteger(offset) && offset > offsets.at(-1) && offset < value.length) offsets.push(offset);
  }
  if (old && old.value === value && old.offsets.length === offsets.length && old.offsets.every((v,i) => v === offsets[i])) return;
  const selection = selectedReplyText(host);
  const nodes = old?.nodes || [], messages = [];
  let index = 0;
  for (let i = 0; i < offsets.length; i++) {
    const source = value.slice(offsets[i], offsets[i + 1]);
    const prev = old?.messages[i];
    const message = prev?.source === source && prev.first === index ? prev : renderMessage(host, nodes, index, source, prev);
    messages.push(message);
    index = message.index;
  }
  while (nodes.length > index) nodes.pop().remove();
  displayedReplies.set(host, {value, offsets, nodes, messages});
  restoreReplySelection(host, selection);
}
