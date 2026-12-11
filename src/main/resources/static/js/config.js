// 全局配置页：编辑「远程方式 → 唤起链接」映射、GitLab、ONES Cookie（工单同步）与
// AI（服务器专用 Key）配置（系统级，全站共享），整体保存到服务端（全站共享）
// 保存以页面当前内容为准全量覆盖；行编辑不实时写回 state，收集发生在保存时
// ONES Cookie 与经验提炼开关均已全局化（三期改造，工单同步相关配置统一在本页维护）；
// 个人中心不再承载工单助手配置

const listBox = document.getElementById('launcher-list');
const mappingBox = document.getElementById('gitlab-mapping-list');

// 服务端当前配置缓存：保存时合并（本页只改 launchers 与 GitLab 字段，其余字段原样带回，
// 避免全量覆盖把其他页面维护的配置清掉）
let currentConfig = {};

// 一行映射：远程方式名 + 唤起链接 + 删除
function launcherRow(name, url) {
    const row = document.createElement('div');
    row.className = 'form-row';

    const nameInput = document.createElement('input');
    nameInput.placeholder = '远程方式名，如：向日葵';
    nameInput.value = name || '';
    row.appendChild(nameInput);

    const urlInput = document.createElement('input');
    urlInput.placeholder = '唤起链接，如：sunlogin://';
    urlInput.value = url || '';
    row.appendChild(urlInput);

    const delBtn = document.createElement('button');
    delBtn.type = 'button';
    delBtn.className = 'icon-btn';
    delBtn.textContent = '删除';
    delBtn.addEventListener('click', () => row.remove());
    row.appendChild(delBtn);
    return row;
}

function renderRows(launchers) {
    listBox.innerHTML = '';
    const keys = Object.keys(launchers || {});
    if (keys.length === 0) {
        const hint = document.createElement('div');
        hint.className = 'empty-hint';
        hint.style.padding = '8px 0';
        hint.textContent = '暂无映射，点击下方「添加映射」';
        listBox.appendChild(hint);
        return;
    }
    keys.forEach(key => listBox.appendChild(launcherRow(key, launchers[key])));
}

document.getElementById('add-launcher').addEventListener('click', () => {
    // 移除「暂无映射」占位提示后追加一行
    listBox.querySelectorAll('.empty-hint').forEach(h => h.remove());
    listBox.appendChild(launcherRow('', ''));
});

// GitLab 仓库映射一行：project 名 + 仓库路径 + 删除（复用 launcherRow 结构）
function mappingRow(name, path) {
    const row = launcherRow(name, path);
    row.querySelectorAll('input')[0].placeholder = 'project 名，如：qdt';
    row.querySelectorAll('input')[1].placeholder = '仓库路径，如：mdzy-qdt/mdzy-qdt-service-qdtms';
    return row;
}

function renderMappingRows(mapping) {
    mappingBox.innerHTML = '';
    const keys = Object.keys(mapping || {});
    if (keys.length === 0) {
        const hint = document.createElement('div');
        hint.className = 'empty-hint';
        hint.style.padding = '8px 0';
        hint.textContent = '暂无映射，点击下方「添加映射」（搜索能匹配准时可不配）';
        mappingBox.appendChild(hint);
        return;
    }
    keys.forEach(key => mappingBox.appendChild(mappingRow(key, mapping[key])));
}

document.getElementById('add-gitlab-mapping').addEventListener('click', () => {
    mappingBox.querySelectorAll('.empty-hint').forEach(h => h.remove());
    mappingBox.appendChild(mappingRow('', ''));
});

// 收集两处映射行的通用逻辑：行内两个 input → key/value，空行丢弃
function collectRows(box) {
    const result = {};
    box.querySelectorAll('.form-row').forEach(row => {
        const inputs = row.querySelectorAll('input');
        const key = inputs[0].value.trim();
        const value = inputs[1].value.trim();
        if (!key || !value) return;
        result[key] = value;
    });
    return result;
}

// 保存：合并本页维护的字段与其余原样带回的字段，返回是否成功
async function doSave() {
    // 重复检测：非空行数 > 收集到的 key 数，说明有重复 key 被覆盖
    const launchers = collectRows(listBox);
    const filledRows = Array.from(listBox.querySelectorAll('.form-row'))
            .filter(row => row.querySelectorAll('input')[0].value.trim()
                    && row.querySelectorAll('input')[1].value.trim()).length;
    if (filledRows > Object.keys(launchers).length
            && !confirm('存在重复的远程方式名，重复项只保留一行，确认保存？')) {
        return false;
    }
    const body = Object.assign({}, currentConfig, {
        launchers: launchers,
        gitlab_base_url: document.getElementById('gitlab-base-url').value.trim(),
        gitlab_api_token: document.getElementById('gitlab-api-token').value.trim(),
        gitlab_project_mapping: collectRows(mappingBox),
        ones_cookie: document.getElementById('ones-cookie').value.trim(),
        insight_auto_enabled: document.getElementById('insight-auto').checked,
        pre_repair_auto_enabled: document.getElementById('prepair-auto').checked,
        ai_base_url: document.getElementById('ai-base-url').value.trim(),
        ai_api_key: document.getElementById('ai-api-key').value.trim(),
        ai_model: document.getElementById('ai-model').value.trim(),
        ai_summary_model: document.getElementById('ai-summary-model').value.trim(),
        ai_cluster_model: document.getElementById('ai-cluster-model').value.trim(),
        ai_call_interval_ms: numOrNull('ai-interval'),
        ai_timeout_ms: numOrNull('ai-timeout'),
        ai_max_retries: numOrNull('ai-retries')
    });
    const saved = await api('/api/config', {
        method: 'PUT',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify(body)
    });
    currentConfig = saved;
    renderRows(saved.launchers); // 服务端归一化后重渲染（清掉空行）
    renderMappingRows(saved.gitlab_project_mapping);
    renderAiFields(saved);
    return true;
}

// 数字项收集：留空提交 null（走服务端默认值）
function numOrNull(id) {
    const raw = document.getElementById(id).value.trim();
    return raw === '' ? null : Number(raw);
}

// 把服务端归一化后的 AI 字段回填页面（password 型 Key 保留已填内容，避免显示 null）
function renderAiFields(config) {
    document.getElementById('ai-base-url').value = config.ai_base_url || '';
    document.getElementById('ai-model').value = config.ai_model || '';
    document.getElementById('ai-summary-model').value = config.ai_summary_model || '';
    document.getElementById('ai-cluster-model').value = config.ai_cluster_model || '';
    document.getElementById('ai-interval').value = config.ai_call_interval_ms == null ? '' : config.ai_call_interval_ms;
    document.getElementById('ai-timeout').value = config.ai_timeout_ms == null ? '' : config.ai_timeout_ms;
    document.getElementById('ai-retries').value = config.ai_max_retries == null ? '' : config.ai_max_retries;
    // Key 仅在用户清空时回填（保存后归一化值与输入一致，一般无需动）
    if (document.getElementById('ai-api-key').value.trim() === '') {
        document.getElementById('ai-api-key').value = config.ai_api_key || '';
    }
}

// 密码类输入框的显示/隐藏切换
document.querySelectorAll('button[data-reveal]').forEach(btn => {
    btn.addEventListener('click', () => {
        const input = document.getElementById(btn.dataset.reveal);
        const show = input.type === 'password';
        input.type = show ? 'text' : 'password';
        btn.textContent = show ? '隐藏' : '显示';
    });
});

document.getElementById('save-config').addEventListener('click', async () => {
    try {
        await doSave();
        toast('已保存');
    } catch (e) {
        alert('保存失败：' + e.message);
    }
});

// 测试连通：先保存（接口测的是已保存的配置），再调测试接口
document.getElementById('gitlab-test').addEventListener('click', async () => {
    const resultBox = document.getElementById('gitlab-test-result');
    resultBox.textContent = '测试中…';
    try {
        if (!(await doSave())) {
            resultBox.textContent = '';
            return;
        }
        const result = await api('/api/config/gitlab/test', { method: 'POST' });
        resultBox.textContent = result.message || (result.ok ? '连通正常' : '不可用');
    } catch (e) {
        resultBox.textContent = '测试失败：' + e.message;
    }
});

// 测试 AI 连通：先保存（接口测的是已保存的全局配置），再调测试接口
document.getElementById('ai-test').addEventListener('click', async () => {
    const resultBox = document.getElementById('ai-test-result');
    resultBox.textContent = '测试中…';
    try {
        if (!(await doSave())) {
            resultBox.textContent = '';
            return;
        }
        const result = await api('/api/config/ai/test', { method: 'POST' });
        resultBox.textContent = result.message || (result.ok ? '连通正常' : '不可用');
    } catch (e) {
        resultBox.textContent = '测试失败：' + e.message;
    }
});

// 页面权限门卫（用户体系 Task 6）：无权限不加载本页数据，整页换为无权限底图
(async () => {
    if (!(await guardPage())) return;
    loadGlobalConfig().then(config => {
        currentConfig = config || {};
        renderRows(config.launchers);
        renderMappingRows(config.gitlab_project_mapping);
        document.getElementById('gitlab-base-url').value = config.gitlab_base_url || '';
        document.getElementById('gitlab-api-token').value = config.gitlab_api_token || '';
        document.getElementById('ones-cookie').value = config.ones_cookie || '';
        document.getElementById('insight-auto').checked = !!config.insight_auto_enabled;
        document.getElementById('prepair-auto').checked = !!config.pre_repair_auto_enabled;
        renderAiFields(config);
    });
})();
