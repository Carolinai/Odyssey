// 临时排查脚本：对比页面/JS 用到的 class 与 style.css 已定义的类，输出缺失清单
const fs = require('fs'), path = require('path');
const root = path.join(__dirname, '..', 'src', 'main', 'resources', 'static');
const used = new Set();
(function scan(dir) {
  for (const f of fs.readdirSync(dir, { withFileTypes: true })) {
    const p = path.join(dir, f.name);
    if (f.isDirectory()) { if (f.name === 'css' || f.name === 'node_modules') continue; scan(p); continue; }
    if (!/\.(html|js)$/.test(f.name)) continue;
    const s = fs.readFileSync(p, 'utf8');
    // 匹配 class="..."（HTML 与 JS 字符串内均为此形式）
    for (const m of s.matchAll(/class="([^"]+)"/g))
      m[1].trim().split(/\s+/).forEach(c => used.add(c));
  }
})(root);
const css = fs.readFileSync(path.join(root, 'css', 'style.css'), 'utf8');
const defined = new Set();
for (const m of css.matchAll(/\.([a-zA-Z][a-zA-Z0-9_-]*)/g)) defined.add(m[1]);
const missing = [...used].filter(c => !defined.has(c)).sort();
console.log('used:', used.size, ' defined:', defined.size);
console.log('missing in css:', JSON.stringify(missing));
// 反向：对每个 HTML 页面截图前先列出其引用的 JS 生成的表格类，辅助人工核对
