// 知识库页（AI 知识库 B1 Task 8）：左侧文件夹树 + 右侧文档列表 + 上传/重试/删除。
// 后端接口（Task 7 已交付，全部 snake_case 响应）：
//   GET    /api/kb/folders                          全量文件夹 [{folder_id,name,parent_id,doc_count,...}]
//   POST   /api/kb/folders                          {name, parentId}（parentId 空 = 根级；请求体键名随控制器 parentId）
//   PUT    /api/kb/folders/{id}                     {name} 重命名
//   DELETE /api/kb/folders/{id}                     → {deleted_doc_ids, cleanup_failed_doc_ids}
//   POST   /api/kb/folders/{id}/documents           multipart files[]（可选 replaceSameName=true）→ 逐文件结果
//   GET    /api/kb/folders/{id}/documents           文档列表 [{doc_id,file_name,parse_status,chunk_count,parse_error,version,updated_at}]
//   DELETE /api/kb/documents/{id}                   → {cleanup_failed}
//   POST   /api/kb/documents/{id}/retry             重新入队解析
// 解析状态五态：待解析/解析中/可检索/解析失败/低质量解析。
// 交互要点：解析中/待解析行 3s 轮询（全部终态即停）；重复内容/同名文件逐条「跳过/仍导入」；
// XSS 防线：列表一律 createElement + textContent，不拼 innerHTML。

const kbEl = id => document.getElementById(id);

let folders = [];            // 全量文件夹缓存（含 doc_count）
let selectedFolderId = null; // 当前选中文件夹 id；null = 未选中
let pollTimer = null;        // 文档轮询定时器（切文件夹/全部终态时清除）
let lastDocsJson = '';       // 上次渲染的文档列表序列化值（相同则跳过重绘，防闪空）
let folderEditorId = null;   // 弹层当前编辑的文件夹 id；null = 新建
let conflictQueue = [];      // 待逐条确认的上传冲突文件队列（duplicated / same_name）
let conflictBusy = false;    // 「仍导入」重传进行中：禁用弹层按钮防重复提交
let kbUploadBatchFiles = []; // 本轮上传的原始 File 列表（含拖入），冲突重传按文件名找回

// ---------- 通用小工具 ----------

function kbPad(n) { return String(n).padStart(2, '0'); }

/** 时间戳（毫秒）→ 北京时间 yyyy-MM-dd HH:mm；空值回显 — */
function kbFmtTime(value) {
    if (value === null || value === undefined || value === '') return '—';
    // updated_at 落库即为 "yyyy-MM-dd HH:mm" 字符串，直接回显；兼容毫秒数值
    if (typeof value === 'string') return value;
    const d = new Date(value);
    if (isNaN(d.getTime())) return String(value);
    return d.getFullYear() + '-' + kbPad(d.getMonth() + 1) + '-' + kbPad(d.getDate())
        + ' ' + kbPad(d.getHours()) + ':' + kbPad(d.getMinutes());
}

/** 提示弹层（people-picker 骨架）：标题 + 正文（\n 换行），确定关闭 */
function kbAlert(title, message) {
    kbEl('kb-alert-title').textContent = title;
    kbEl('kb-alert-body').textContent = message;
    kbEl('kb-alert-mask').style.display = 'flex';
}

/** 关闭提示弹层 */
function kbCloseAlert() {
    kbEl('kb-alert-mask').style.display = 'none';
}

// ---------- 文件夹树 ----------

/** folder_id → 文件夹对象 */
function kbFolderById(id) {
    return folders.find(f => f.folder_id === id) || null;
}

/** 某文件夹的子文件夹（按名称排序，树稳定不跳） */
function kbChildrenOf(parentId) {
    return folders
        .filter(f => (f.parent_id || null) === parentId)
        .sort((a, b) => String(a.name).localeCompare(String(b.name), 'zh'));
}

/** 文件夹深度（根级 = 1）；建子文件夹层级 ≤3：父深度 <3 才允许 */
function kbFolderDepth(id) {
    let depth = 0;
    let cur = kbFolderById(id);
    while (cur && depth < 10) { // 上限防脏数据成环
        depth++;
        cur = kbFolderById(cur.parent_id || null);
    }
    return depth;
}

/** 子树文档总数（删除确认弹窗用）：sum(doc_count) */
function kbSubtreeDocCount(id) {
    let total = kbFolderById(id) ? Number(kbFolderById(id).doc_count || 0) : 0;
    kbChildrenOf(id).forEach(c => { total += kbSubtreeDocCount(c.folder_id); });
    return total;
}

/** 渲染文件夹树：根级列表 + 子级逐层缩进（层级≤3） */
function kbRenderTree() {
    const box = kbEl('kb-tree');
    box.innerHTML = '';
    const roots = kbChildrenOf(null);
    if (roots.length === 0) {
        const tip = document.createElement('div');
        tip.className = 'kb-tree-empty';
        tip.textContent = '还没有文件夹，点上方「+ 新建」创建';
        box.appendChild(tip);
        return;
    }
    const appendItems = (parentId, depth) => {
        kbChildrenOf(parentId).forEach(folder => {
            box.appendChild(kbBuildTreeItem(folder, depth));
            appendItems(folder.folder_id, depth + 1); // 层级≤3 由建folder时限制，渲染端不再截断
        });
    };
    appendItems(null, 1);
}

/** 单个树节点：名称 + 文档数徽标；选中态高亮 */
function kbBuildTreeItem(folder, depth) {
    const item = document.createElement('div');
    item.className = 'kb-tree-item' + (folder.folder_id === selectedFolderId ? ' active' : '');
    item.style.paddingLeft = (8 + (depth - 1) * 18) + 'px'; // 子级逐层缩进
    item.title = folder.name;

    const name = document.createElement('span');
    name.className = 'kb-tree-name';
    name.textContent = folder.name;
    item.appendChild(name);

    const count = document.createElement('span');
    count.className = 'kb-tree-count';
    count.textContent = String(Number(folder.doc_count || 0));
    item.appendChild(count);

    item.addEventListener('click', () => kbSelectFolder(folder.folder_id));
    return item;
}

/** 选中文件夹：停旧轮询 → 刷新按钮启停 → 加载该文件夹文档 */
function kbSelectFolder(folderId) {
    if (selectedFolderId === folderId) return;
    kbStopPoll();
    selectedFolderId = folderId;
    lastDocsJson = ''; // 强制重绘（文件夹已切换）
    kbSyncActionButtons();
    kbRenderTree();
    kbLoadDocs();
}

/** 按选中态启停：重命名/删除/上传 需先选中文件夹 */
function kbSyncActionButtons() {
    const has = !!selectedFolderId;
    kbEl('kb-folder-rename').disabled = !has;
    kbEl('kb-folder-del').disabled = !has;
    kbEl('kb-upload').disabled = !has;
    const folder = has ? kbFolderById(selectedFolderId) : null;
    kbEl('kb-folder-name').textContent = folder ? folder.name : '未选择文件夹';
}

/** 拉取全量文件夹：选中项被删时自动回落到第一个根级 */
async function kbLoadFolders() {
    folders = await api('/api/kb/folders');
    if (selectedFolderId && !kbFolderById(selectedFolderId)) {
        selectedFolderId = null;
    }
    if (!selectedFolderId) {
        const roots = kbChildrenOf(null);
        if (roots.length > 0) selectedFolderId = roots[0].folder_id;
    }
    kbSyncActionButtons();
    kbRenderTree();
}

// ---------- 新建 / 重命名文件夹弹层 ----------

function kbOpenFolderModal(editId) {
    folderEditorId = editId || null;
    const isEdit = !!editId;
    kbEl('kb-folder-modal-title').textContent = isEdit ? '重命名文件夹' : '新建文件夹';
    const folder = isEdit ? kbFolderById(editId) : null;
    // 父级提示：新建 = 选中文件夹（深度<3）或根层级；重命名 = 显示原名
    if (isEdit) {
        kbEl('kb-folder-parent-hint').textContent = '原名称：' + (folder ? folder.name : '');
        kbEl('kb-folder-name-input').value = folder ? folder.name : '';
    } else {
        const parent = selectedFolderId && kbFolderDepth(selectedFolderId) < 3
            ? kbFolderById(selectedFolderId) : null;
        kbEl('kb-folder-parent-hint').textContent = parent
            ? '将在「' + parent.name + '」下新建子文件夹' : '将新建在根层级';
        kbEl('kb-folder-name-input').value = '';
    }
    kbEl('kb-folder-error').style.display = 'none';
    kbEl('kb-folder-mask').style.display = 'flex';
    kbEl('kb-folder-name-input').focus();
}

function kbCloseFolderModal() {
    kbEl('kb-folder-mask').style.display = 'none';
    folderEditorId = null;
}

/** 弹层保存：新建 POST / 重命名 PUT；校验失败 400 的 message 显示在弹层内 */
async function kbSaveFolder() {
    const isEdit = !!folderEditorId; // 先留形态：关闭弹层会清 folderEditorId
    const name = kbEl('kb-folder-name-input').value.trim();
    const errBox = kbEl('kb-folder-error');
    if (!name) {
        errBox.textContent = '文件夹名称不能为空';
        errBox.style.display = 'block';
        return;
    }
    try {
        if (folderEditorId) {
            await api('/api/kb/folders/' + folderEditorId, {
                method: 'PUT',
                headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify({ name: name })
            });
        } else {
            // 请求体键名随控制器：parentId（空 = 根级）；父级 = 深度<3 的选中文件夹，否则根级
            const parentId = (!folderEditorId && selectedFolderId && kbFolderDepth(selectedFolderId) < 3)
                ? selectedFolderId : null;
            await api('/api/kb/folders', {
                method: 'POST',
                headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify({ name: name, parentId: parentId || undefined })
            });
        }
        kbCloseFolderModal();
        await kbLoadFolders();
        toast(isEdit ? '已重命名' : '文件夹已创建');
    } catch (e) {
        errBox.textContent = e.message;
        errBox.style.display = 'block';
    }
}

/** 删除文件夹：确认弹窗提示文档数；cleanup_failed_doc_ids 非空时追加提示 */
async function kbDeleteFolder() {
    const folder = kbFolderById(selectedFolderId);
    if (!folder) return;
    const docCount = kbSubtreeDocCount(folder.folder_id);
    const childCount = kbChildrenOf(folder.folder_id).length;
    const message = '将删除文件夹「' + folder.name + '」'
        + (childCount > 0 ? '及其 ' + childCount + ' 个子文件夹' : '')
        + '，共 ' + docCount + ' 个文档，不可恢复。确认删除？';
    if (!(await appConfirm(message))) return;
    try {
        const data = await api('/api/kb/folders/' + folder.folder_id, { method: 'DELETE' });
        const failed = data && Array.isArray(data.cleanup_failed_doc_ids) ? data.cleanup_failed_doc_ids : [];
        if (failed.length > 0) {
            kbAlert('删除完成（部分清理失败）',
                '文件夹已删除，但有 ' + failed.length + ' 个文档的云端索引清理失败，'
                + '可能残留少量向量数据，请联系管理员核查。');
        } else {
            toast('文件夹已删除');
        }
        kbStopPoll();
        selectedFolderId = null;
        lastDocsJson = '';
        await kbLoadFolders();
        await kbLoadDocs();
    } catch (e) {
        kbAlert('删除失败', e.message);
    }
}

// ---------- 文档列表 ----------

/** 是否存在未终态（待解析/解析中）行：true 时继续轮询 */
function kbNeedsPoll() {
    return docs && docs.some(d => d.parse_status === '待解析' || d.parse_status === '解析中');
}

let docs = []; // 当前文件夹文档缓存（与 kbNeedsPoll 同文件作用域声明提升，见下方使用）

function kbStopPoll() {
    if (pollTimer) { clearTimeout(pollTimer); pollTimer = null; }
}

/** 解析状态 → 徽标样式类（五态分色：可检索绿/解析中蓝/待解析灰/解析失败红/低质量橙） */
function kbStatusClass(status) {
    switch (status) {
        case '可检索': return 'kb-status-ready';
        case '解析中': return 'kb-status-parsing';
        case '解析失败': return 'kb-status-failed';
        case '低质量解析': return 'kb-status-low';
        default: return 'kb-status-pending'; // 待解析与其余未知值统一灰
    }
}

/** 渲染文档表格（数据与上次相同则跳过，防轮询重绘闪烁） */
function kbRenderDocs() {
    const json = JSON.stringify(docs);
    if (json === lastDocsJson) return;
    lastDocsJson = json;

    const tbody = kbEl('kb-doc-tbody');
    const empty = kbEl('kb-doc-empty');
    const table = kbEl('kb-doc-table');
    tbody.innerHTML = '';
    if (!selectedFolderId) {
        table.style.display = 'none';
        empty.style.display = 'block';
        empty.textContent = '尚未选择文件夹';
        return;
    }
    if (docs.length === 0) {
        table.style.display = 'none';
        empty.style.display = 'block';
        empty.textContent = '该文件夹还没有文档，点右上「上传文档」或直接拖入文件';
        return;
    }
    table.style.display = '';
    empty.style.display = 'none';
    docs.forEach(doc => tbody.appendChild(kbBuildDocRow(doc)));
}

/** 单行文档：文件名（失败原因副行）/ 状态徽标 / 切片数 / 版本 / 更新时间 / 重试+删除 */
function kbBuildDocRow(doc) {
    const tr = document.createElement('tr');

    const tdName = document.createElement('td');
    tdName.className = 'kb-col-name';
    tdName.title = doc.file_name || '';
    tdName.textContent = doc.file_name || '—';
    if (doc.parse_status === '解析失败' || doc.parse_status === '低质量解析') {
        if (doc.parse_error) {
            const errLine = document.createElement('span');
            errLine.className = 'kb-parse-error';
            errLine.title = doc.parse_error;
            errLine.textContent = doc.parse_error;
            tdName.appendChild(errLine);
        }
    }
    tr.appendChild(tdName);

    const tdStatus = document.createElement('td');
    const badge = document.createElement('span');
    badge.className = 'kb-badge ' + kbStatusClass(doc.parse_status);
    badge.textContent = doc.parse_status || '—';
    tdStatus.appendChild(badge);
    tr.appendChild(tdStatus);

    const tdChunks = document.createElement('td');
    tdChunks.textContent = String(Number(doc.chunk_count || 0));
    tr.appendChild(tdChunks);

    const tdVersion = document.createElement('td');
    tdVersion.textContent = 'v' + Number(doc.version || 1);
    tr.appendChild(tdVersion);

    const tdTime = document.createElement('td');
    tdTime.textContent = kbFmtTime(doc.updated_at);
    tr.appendChild(tdTime);

    const tdOps = document.createElement('td');
    const ops = document.createElement('div');
    ops.className = 'kb-row-actions';
    // 重试：仅失败/低质量形态展示（待解析/解析中已在队列，可检索无需重跑）
    if (doc.parse_status === '解析失败' || doc.parse_status === '低质量解析') {
        const retryBtn = document.createElement('button');
        retryBtn.type = 'button';
        retryBtn.className = 'btn btn-plain';
        retryBtn.textContent = '重试';
        retryBtn.addEventListener('click', () => kbRetryDoc(doc));
        ops.appendChild(retryBtn);
    }
    const delBtn = document.createElement('button');
    delBtn.type = 'button';
    delBtn.className = 'btn btn-danger';
    delBtn.textContent = '删除';
    delBtn.addEventListener('click', () => kbDeleteDoc(doc));
    ops.appendChild(delBtn);
    tdOps.appendChild(ops);
    tr.appendChild(tdOps);
    return tr;
}

/** 拉取当前文件夹文档：内容变化才重绘；存在解析中/待解析行时 3s 后续拉（全部终态即停） */
async function kbLoadDocs() {
    kbStopPoll();
    if (!selectedFolderId) {
        docs = [];
        kbRenderDocs();
        return;
    }
    try {
        docs = await api('/api/kb/folders/' + selectedFolderId + '/documents');
    } catch (e) {
        // 文件夹被并发删除等场景：列表拉取失败不弹窗打断，交由树刷新兜底
        docs = [];
    }
    kbRenderDocs();
    if (kbNeedsPoll()) {
        pollTimer = setTimeout(() => { kbLoadDocs(); }, 3000);
    }
}

/** 重新解析：POST retry 后立即刷新（状态回到待解析，轮询自动接管） */
async function kbRetryDoc(doc) {
    try {
        await api('/api/kb/documents/' + doc.doc_id + '/retry', { method: 'POST' });
        toast('已重新排队解析');
        await kbLoadDocs();
    } catch (e) {
        kbAlert('重试失败', e.message);
    }
}

/** 删除文档：确认后级联删除；cleanup_failed=true 时提示云端索引清理失败 */
async function kbDeleteDoc(doc) {
    if (!(await appConfirm('确认删除文档「' + (doc.file_name || '') + '」？删除后不可恢复。'))) return;
    try {
        const data = await api('/api/kb/documents/' + doc.doc_id, { method: 'DELETE' });
        if (data && data.cleanup_failed) {
            kbAlert('删除完成（部分清理失败）',
                '文档已删除，但云端索引清理失败，可能残留少量向量数据，请联系管理员核查。');
        } else {
            toast('文档已删除');
        }
        await kbLoadDocs();
        await kbLoadFolders(); // doc_count 已变，同步树徽标
    } catch (e) {
        kbAlert('删除失败', e.message);
    }
}

// ---------- 上传（多选 + 拖入；冲突逐条确认） ----------

/** 触发文件选择框 */
function kbPickFiles() {
    if (!selectedFolderId) { toast('请先选择文件夹'); return; }
    kbEl('kb-file').click();
}

/** 上传一批文件到当前文件夹：replaceSameName=true 表示用户已确认「仍导入」 */
async function kbUploadFiles(fileList, replaceSameName) {
    const fd = new FormData();
    for (let i = 0; i < fileList.length; i++) {
        fd.append('files', fileList[i]);
    }
    if (replaceSameName) {
        // 请求参数名随控制器：replaceSameName（确认替换语义）
        fd.append('replaceSameName', 'true');
    }
    return api('/api/kb/folders/' + selectedFolderId + '/documents', {
        method: 'POST',
        body: fd
    });
}

/** 上传入口：逐文件结果分流 → 成功 / 冲突（逐条确认）/ 拒绝（汇总提示） */
async function kbStartUpload(fileList) {
    if (!fileList || fileList.length === 0) return;
    if (!selectedFolderId) { toast('请先选择文件夹'); return; }
    kbUploadBatchFiles = fileList; // 冲突「仍导入」时按名从本批原始 File 找回（拖入上传不走文件框）
    let results;
    try {
        results = await kbUploadFiles(fileList, false);
    } catch (e) {
        // 全部文件被业务校验拒绝时后端整体 400，message 即逐条原因拼接
        kbAlert('上传失败', e.message);
        return;
    }
    const conflicts = [];  // duplicated / same_name：待用户逐条确认
    const messages = [];   // rejected / io_error 的提示语
    let okCount = 0;
    (Array.isArray(results) ? results : []).forEach(item => {
        if (item && (item.duplicated || item.same_name)) {
            conflicts.push(item);
        } else if (item && item.rejected) {
            messages.push(item.message || ('文件上传被拒绝：' + (item.file_name || '')));
        } else {
            okCount++;
        }
    });
    if (conflicts.length > 0) {
        await kbRunConflictQueue(conflicts);
    }
    // 冲突处理完毕（含「仍导入」重传），刷新文档列表与树徽标
    await Promise.all([kbLoadDocs(), kbLoadFolders()]);
    if (messages.length > 0) {
        kbAlert('部分文件未导入', messages.join('\n'));
    } else if (okCount > 0) {
        toast('已上传 ' + okCount + ' 个文件，解析进行中');
    }
}

/** 冲突队列逐条确认：跳过 = 不导入；仍导入 = 只重传该文件（replaceSameName=true） */
function kbRunConflictQueue(conflicts) {
    return new Promise(resolve => {
        conflictQueue = conflicts.slice();
        const mask = kbEl('kb-conflict-mask');

        const finish = () => {
            mask.style.display = 'none';
            resolve();
        };

        /** 展示队首冲突；队列空时收口 */
        const showNext = () => {
            const item = conflictQueue.shift();
            if (!item) { finish(); return; }
            kbEl('kb-conflict-file').textContent = item.file_name || '';
            const reasons = [];
            if (item.duplicated) reasons.push('文件夹内已存在相同内容的文件');
            if (item.same_name) reasons.push('文件夹内已存在同名文件（内容不同）');
            kbEl('kb-conflict-reason').textContent = reasons.join('；') + '。'
                + '「仍导入」将替换旧文档并使版本号 +1。';
            kbEl('kb-conflict-error').style.display = 'none';
            kbEl('kb-conflict-progress').textContent =
                '待确认 ' + (conflictQueue.length + 1) + ' 个';
            conflictBusy = false;
            kbEl('kb-conflict-skip').disabled = false;
            kbEl('kb-conflict-replace').disabled = false;
        };

        /** 按钮统一入口：skip 跳过 / replace 重传 */
        const act = async replace => {
            if (conflictBusy) return;
            const current = kbEl('kb-conflict-file').textContent;
            if (!replace) { showNext(); return; }
            conflictBusy = true;
            kbEl('kb-conflict-skip').disabled = true;
            kbEl('kb-conflict-replace').disabled = true;
            // 从本轮上传的原始 File 列表按文件名找回该文件，只重传这一个（拖入上传同样可找回）
            const file = Array.from(kbUploadBatchFiles || [])
                .find(f => f.name === current);
            if (!file) {
                conflictBusy = false;
                kbEl('kb-conflict-error').textContent = '未找到原文件，无法重传，请重新上传';
                kbEl('kb-conflict-error').style.display = 'block';
                return;
            }
            try {
                const results = await kbUploadFiles([file], true);
                const bad = (Array.isArray(results) ? results : [])
                    .filter(r => r && r.rejected)
                    .map(r => r.message || r.file_name);
                if (bad.length > 0) {
                    // 替换重传仍被拒（如文件被并发改动）：留在本条，提示后可重选
                    kbEl('kb-conflict-error').textContent = bad.join('\n');
                    kbEl('kb-conflict-error').style.display = 'block';
                    conflictBusy = false;
                    kbEl('kb-conflict-skip').disabled = false;
                    kbEl('kb-conflict-replace').disabled = false;
                    return;
                }
                showNext();
            } catch (e) {
                kbEl('kb-conflict-error').textContent = e.message;
                kbEl('kb-conflict-error').style.display = 'block';
                conflictBusy = false;
                kbEl('kb-conflict-skip').disabled = false;
                kbEl('kb-conflict-replace').disabled = false;
            }
        };

        kbEl('kb-conflict-skip').onclick = () => act(false);
        kbEl('kb-conflict-replace').onclick = () => act(true);
        kbEl('kb-conflict-close').onclick = () => act(false); // 关闭 × = 跳过本条
        showNext();
        mask.style.display = 'flex';
    });
}

// ---------- 初始化 ----------

async function kbInit() {
    // 页面权限门卫（kb 未登记权限点：登录即可，与后端 B1 口径一致）
    if (!(await guardPage('kb'))) return;

    // 文件夹操作
    kbEl('kb-folder-new').addEventListener('click', () => kbOpenFolderModal(null));
    kbEl('kb-folder-rename').addEventListener('click', () => kbOpenFolderModal(selectedFolderId));
    kbEl('kb-folder-del').addEventListener('click', kbDeleteFolder);
    kbEl('kb-folder-close').addEventListener('click', kbCloseFolderModal);
    kbEl('kb-folder-cancel').addEventListener('click', kbCloseFolderModal);
    kbEl('kb-folder-save').addEventListener('click', kbSaveFolder);

    // 上传
    kbEl('kb-upload').addEventListener('click', kbPickFiles);
    kbEl('kb-file').addEventListener('change', async () => {
        const files = Array.from(kbEl('kb-file').files || []);
        kbEl('kb-file').value = ''; // 先清空：同批文件二次选择也能触发 change
        await kbStartUpload(files);
    });

    // 拖入上传：右侧整页可拖（dragover 高亮，drop 上传）
    const main = kbEl('kb-main');
    let dragDepth = 0; // 嵌套子元素进出计数，避免闪烁
    main.addEventListener('dragenter', e => {
        e.preventDefault();
        dragDepth++;
        main.classList.add('kb-dragover');
    });
    main.addEventListener('dragover', e => { e.preventDefault(); });
    main.addEventListener('dragleave', () => {
        dragDepth = Math.max(0, dragDepth - 1);
        if (dragDepth === 0) main.classList.remove('kb-dragover');
    });
    main.addEventListener('drop', e => {
        e.preventDefault();
        dragDepth = 0;
        main.classList.remove('kb-dragover');
        const files = Array.from(e.dataTransfer && e.dataTransfer.files ? e.dataTransfer.files : []);
        kbStartUpload(files);
    });

    // 提示弹层
    kbEl('kb-alert-close').addEventListener('click', kbCloseAlert);
    kbEl('kb-alert-ok').addEventListener('click', kbCloseAlert);

    // 初次加载：文件夹 → 选中第一个根级 → 文档列表
    try {
        await kbLoadFolders();
    } catch (e) {
        kbEl('kb-tree').innerHTML = '';
        const tip = document.createElement('div');
        tip.className = 'kb-tree-empty';
        tip.textContent = '文件夹加载失败：' + e.message;
        kbEl('kb-tree').appendChild(tip);
        return;
    }
    await kbLoadDocs();
}

document.addEventListener('DOMContentLoaded', kbInit);
