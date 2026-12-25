/**
 * 最小 LaTeX 插件（替代 @vscode/markdown-it-katex 的 CDN 依赖）。
 *
 * 只做两件事：把行内 `$...$` 与块级 `$$...$$` 交给 katex 渲染，失败时退回转义后的原文。
 * 之所以自己写：上游插件只发 ESM（要从 esm.sh 现拉），而预览页必须在**离线**时也能用；
 * 这里保持 markdown-it 原生 token 流，不引入额外运行时。
 */
(function (root) {
  'use strict';

  function render(tex, opts) {
    if (!root.katex || !tex) return null;
    try {
      return root.katex.renderToString(tex, {
        throwOnError: false,
        displayMode: !!(opts && opts.displayMode),
        strict: 'ignore',
      });
    } catch (e) {
      return null;
    }
  }

  function mathPlugin(md) {
    // 行内：$...$（同一行内、非空、不把 $$ 当行内）
    md.inline.ruler.after('escape', 'math_inline', function (state, silent) {
      const start = state.pos;
      if (state.src.charCodeAt(start) !== 0x24) return false;
      let pos = start + 1;
      if (state.src.charCodeAt(pos) === 0x24) return false;
      while (pos < state.posMax) {
        const ch = state.src.charCodeAt(pos);
        if (ch === 0x0a) return false;
        if (ch === 0x24) break;
        pos++;
      }
      if (pos >= state.posMax || pos === start + 1) return false;
      if (!silent) {
        const token = state.push('math_inline', '', 0);
        token.content = state.src.slice(start + 1, pos);
        token.markup = '$';
      }
      state.pos = pos + 1;
      return true;
    });

    md.renderer.rules.math_inline = function (tokens, idx) {
      const html = render(tokens[idx].content, { displayMode: false });
      return html !== null ? html : md.utils.escapeHtml(tokens[idx].content);
    };

    // 块级：独占一行的 $$ ... $$（允许多行算式）
    md.block.ruler.before('fence', 'math_block', function (state, startLine, endLine, silent) {
      const startPos = state.bMarks[startLine] + state.tShift[startLine];
      const max = state.eMarks[startLine];
      if (state.src.slice(startPos, startPos + 2) !== '$$') return false;
      let nextLine = startLine;
      let content = state.src.slice(startPos + 2, max);
      if (content.trim().endsWith('$$')) {
        content = content.trim().slice(0, -2);
        if (!silent) {
          const token = state.push('math_block', '', 0);
          token.block = true;
          token.content = content.trim();
          token.markup = '$$';
          token.map = [startLine, startLine + 1];
        }
        state.line = startLine + 1;
        return true;
      }
      let found = -1;
      for (nextLine = startLine + 1; nextLine < endLine; nextLine++) {
        const lineStart = state.bMarks[nextLine] + state.tShift[nextLine];
        const lineEnd = state.eMarks[nextLine];
        const text = state.src.slice(lineStart, lineEnd);
        if (text.trim() === '$$') {
          found = nextLine;
          break;
        }
      }
      if (found === -1) return false;
      if (!silent) {
        const token = state.push('math_block', '', 0);
        token.block = true;
        token.content = state.getLines(startLine + 1, found, state.tShift[startLine], true).trim();
        token.markup = '$$';
        token.map = [startLine, found + 1];
      }
      state.line = found + 1;
      return true;
    }, { alt: ['paragraph', 'reference', 'blockquote'] });

    md.renderer.rules.math_block = function (tokens, idx) {
      const html = render(tokens[idx].content, { displayMode: true });
      return html !== null ? html : `<pre>${md.utils.escapeHtml(tokens[idx].content)}</pre>`;
    };
  }

  root.markdownItKatex = mathPlugin;
})(typeof window !== 'undefined' ? window : this);
