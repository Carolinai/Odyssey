// 菜单管理页：编辑全局菜单（两级结构：分组可改名/排序/显隐/增删，子项与平铺项可改名/改址/排序/显隐）
// 编辑基于服务端全局配置的副本（未配置时为内置默认），保存后整体写回服务端，所有用户生效

let items = null; // 页面初始化拉到全局菜单后填充（见底部 IIFE）

const listBox = document.getElementById('menu-list');

// 一行菜单项编辑（组内子项与顶层平铺项共用）：显示开关 + 名称 + 链接 + 上移/下移 + 删除
// list 为该项所属数组（顶层 items 或某组的 children），index 为其在数组中的位置
function menuRow(list, index) {
    const item = list[index];
    const row = document.createElement('div');
    row.className = 'form-row menu-editor-row';

    const visible = document.createElement('input');
    visible.type = 'checkbox';
    visible.checked = item.visible !== false;
    visible.title = '是否在菜单中显示';
    visible.addEventListener('change', () => { item.visible = visible.checked; });
    row.appendChild(visible);

    const labelInput = document.createElement('input');
    labelInput.className = 'menu-name';
    labelInput.placeholder = '菜单名称';
    labelInput.value = item.label || '';
    labelInput.addEventListener('input', () => { item.label = labelInput.value; });
    row.appendChild(labelInput);

    const urlInput = document.createElement('input');
    urlInput.placeholder = '链接，如 /decrypt.html 或 https://…';
    urlInput.value = item.url || '';
    urlInput.addEventListener('input', () => { item.url = urlInput.value; });
    row.appendChild(urlInput);

    row.appendChild(moveBtn(list, index, -1, '上移'));
    row.appendChild(moveBtn(list, index, 1, '下移'));

    const delBtn = document.createElement('button');
    delBtn.type = 'button';
    delBtn.className = 'icon-btn';
    delBtn.textContent = '删除';
    delBtn.addEventListener('click', () => {
        if (!confirm('确认删除菜单项「' + (item.label || '') + '」？（保存后生效，可用恢复默认找回内置菜单）')) return;
        list.splice(index, 1);
        renderList();
    });
    row.appendChild(delBtn);
    return row;
}

// 上移/下移按钮：在所属数组内交换位置
function moveBtn(list, index, delta, title) {
    const btn = document.createElement('button');
    btn.type = 'button';
    btn.className = 'icon-btn';
    btn.textContent = delta < 0 ? '↑' : '↓';
    btn.title = title;
    btn.disabled = delta < 0 ? index === 0 : index === list.length - 1;
    btn.addEventListener('click', () => {
        [list[index + delta], list[index]] = [list[index], list[index + delta]];
        renderList();
    });
    return btn;
}

// 分组块：组头编辑行（显隐 + 组名 + 上移/下移 + 删除组）+ 缩进的子项行 + 添加子菜单
function groupBlock(group, index) {
    const block = document.createElement('div');
    block.className = 'menu-group-editor';

    const head = document.createElement('div');
    head.className = 'form-row menu-editor-row menu-group-editor-head';

    const visible = document.createElement('input');
    visible.type = 'checkbox';
    visible.checked = group.visible !== false;
    visible.title = '是否在菜单中显示整组';
    visible.addEventListener('change', () => { group.visible = visible.checked; });
    head.appendChild(visible);

    const labelInput = document.createElement('input');
    labelInput.className = 'menu-name';
    labelInput.placeholder = '分组名称';
    labelInput.value = group.label || '';
    labelInput.addEventListener('input', () => { group.label = labelInput.value; });
    head.appendChild(labelInput);

    // 占位：与子项行的链接输入框对齐（组头没有地址）
    const urlPh = document.createElement('div');
    urlPh.className = 'menu-group-url-ph';
    head.appendChild(urlPh);

    head.appendChild(moveBtn(items, index, -1, '上移'));
    head.appendChild(moveBtn(items, index, 1, '下移'));

    const delBtn = document.createElement('button');
    delBtn.type = 'button';
    delBtn.className = 'icon-btn';
    delBtn.textContent = '删除组';
    delBtn.title = '删除分组，子菜单提升回顶层';
    delBtn.addEventListener('click', () => {
        if (!confirm('确认删除分组「' + (group.label || '') + '」？组内子菜单将提升到顶层（保存后生效）。')) return;
        const children = group.children || [];
        items.splice(index, 1, ...children); // 删组并原地提升子项，不丢数据
        renderList();
    });
    head.appendChild(delBtn);
    block.appendChild(head);

    const childrenBox = document.createElement('div');
    childrenBox.className = 'menu-group-editor-items';
    (group.children || []).forEach((c, i) => childrenBox.appendChild(menuRow(group.children, i)));
    block.appendChild(childrenBox);

    const addChild = document.createElement('button');
    addChild.type = 'button';
    addChild.className = 'icon-btn';
    addChild.textContent = '+ 添加子菜单';
    addChild.addEventListener('click', () => {
        if (!group.children) group.children = [];
        group.children.push({ label: '', url: '', visible: true });
        renderList();
    });
    block.appendChild(addChild);

    return block;
}

function renderList() {
    listBox.innerHTML = '';
    if (items.length === 0) {
        const hint = document.createElement('div');
        hint.className = 'empty-hint';
        hint.style.padding = '8px 0';
        hint.textContent = '暂无菜单项，点击下方「添加分组」或「添加自定义菜单」';
        listBox.appendChild(hint);
        return;
    }
    items.forEach((item, i) => {
        if (item && item.children) listBox.appendChild(groupBlock(item, i));
        else listBox.appendChild(menuRow(items, i));
    });
}

document.getElementById('add-group').addEventListener('click', () => {
    items.push({ key: 'group-custom-' + Date.now(), label: '新分组', children: [], visible: true });
    renderList();
});

document.getElementById('add-menu').addEventListener('click', () => {
    items.push({ label: '', url: '', visible: true });
    renderList();
});

document.getElementById('save-menus').addEventListener('click', async () => {
    // 丢弃未填名称或地址的子项/平铺项（内置项的 key 保留，供菜单管理识别与高亮）；
    // 组名被清空但组内还有合法子项时保留整组（防止改组名途中点保存静默丢数据），仅空名空组丢弃
    items.forEach(m => {
        if (m && m.children) m.children = m.children.filter(c => (c.label || '').trim() && (c.url || '').trim());
    });
    items = items.filter(m => m && ((m.children && ((m.label || '').trim() || m.children.length > 0)) || (!m.children && (m.label || '').trim() && (m.url || '').trim())));
    items.forEach(m => {
        // 空名组兜底命名，避免侧栏出现无标题的组头
        if (m && m.children && !(m.label || '').trim()) m.label = '未命名分组';
    });
    try {
        // 全局保存：服务端落盘 menus.yaml，所有用户即时按此渲染
        const data = await api('/api/menus', {
            method: 'PUT',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({ items: items })
        });
        _globalMenus = (data && Array.isArray(data.items)) ? data.items : items; // 本页缓存即时更新
        renderSidebar(); // 左侧菜单即时生效
        renderList();
        toast('已保存（全局生效，所有用户）');
    } catch (e) {
        toast('保存失败：' + e.message);
        renderList();
    }
});

document.getElementById('reset-menus').addEventListener('click', async () => {
    if (!confirm('确认恢复为内置默认菜单？将清除全局菜单配置，对所有用户生效。')) return;
    try {
        await api('/api/menus', { method: 'DELETE' });
        _globalMenus = null;
        items = JSON.parse(JSON.stringify(DEFAULT_MENUS));
        renderSidebar();
        renderList();
        toast('已恢复内置默认（全局生效）');
    } catch (e) {
        toast('恢复失败：' + e.message);
    }
});

// 页面权限门卫（用户体系 Task 6）：无权限不加载本页数据，整页换为无权限底图
(async () => {
    if (!(await guardPage())) return;
    await loadGlobalMenus(); // 编辑基准：服务端全局配置（未配置回退内置默认）
    items = JSON.parse(JSON.stringify(_globalMenus || DEFAULT_MENUS));
    renderList();
})();
