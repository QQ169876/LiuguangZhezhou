const icDir = `data:image/svg+xml,<svg xmlns='http://www.w3.org/2000/svg' viewBox='0 0 24 24' fill='%23F5A623'><path d='M10 4H4c-1.1 0-2 .9-2 2v12c0 1.1.9 2 2 2h16c1.1 0 2-.9 2-2V8c0-1.1-.9-2-2-2h-8l-2-2z'/></svg>`;
const icFile = `data:image/svg+xml,<svg xmlns='http://www.w3.org/2000/svg' viewBox='0 0 24 24' fill='%23717970'><path d='M14 2H6c-1.1 0-2 .9-2 2v16c0 1.1.9 2 2 2h12c1.1 0 2-.9 2-2V8l-6-6zm4 18H6V4h7v5h5v11z'/></svg>`;
let currentRoot = '';
let currentFile = '';
let currentParent = '';
let longPressTimer = null;
let longPressTriggered = false;
let pendingDelFolder = null;
let warnToastTimer = null;
let danmakuMode = 1;
let danmakuSize = 25;
let dialogClosing = false;

function search() {
    doAction('search', { word: $('#keyword').val() });
}

function push() {
    doAction('push', { url: $('#push_url').val() });
}

function setting() {
    doAction('setting', { text: $('#setting_text').val(), name: $('#setting_name').val() });
}

function webdav() {
    doAction('webdav', { url: $('#webdav_url').val(), authMode: $('#webdav_auth').val(), user: $('#webdav_user').val(), pass: $('#webdav_pass').val(), folder: $('#webdav_folder').val() });
    warnToast('已提交，請查看設備提示');
}

function moontv() {
    doAction('moontv', { url: $('#moontv_url').val(), user: $('#moontv_user').val(), pass: $('#moontv_pass').val() });
    warnToast('已提交，請查看設備提示');
}

function music() {
    doAction('music', { url: $('#music_url').val(), pass: $('#music_pass').val(), jx: $('#music_jx').val(), script: $('#music_script').val() });
    warnToast('已提交，請查看設備提示');
}

// 隨便聽聽：不用填地址密碼，直接讓設備隨機播內置列表
function musicRandom() {
    doAction('random', {});
    warnToast('已讓設備隨便聽聽，請查看設備');
}

function ai() {
    doAction('ai', { name: $('#ai_name').val(), endpoint: $('#ai_endpoint').val(), key: $('#ai_key').val(), model: $('#ai_model').val() });
    warnToast('已提交，請查看設備提示');
}

function socks() {
    doAction('socks', { host: $('#socks_host').val(), port: $('#socks_port').val(), user: $('#socks_user').val(), pass: $('#socks_pass').val() });
    warnToast('已提交，請查看設備提示');
}

function sendDanmaku() {
    const text = $('#danmaku_text').val().trim();
    if (!text) return;
    doAction('danmaku', { text: `[0.0,${danmakuMode},${danmakuSize},16777215]${text}` });
    $('#danmaku_text').val('');
}

function showDanmakuModeDialog() {
    $('#danmakuModeDialog .md-dialog-list-item').removeClass('active');
    $(`#danmakuModeDialog .md-dialog-list-item[data-val="${danmakuMode}"]`).addClass('active');
    openDialog('danmakuModeDialog');
}

function setDanmakuMode(val, label) {
    danmakuMode = val;
    $('#danmaku_mode_label').text(label);
    closeDialog('danmakuModeDialog');
}

function showDanmakuSizeDialog() {
    $('#danmakuSizeDialog .md-dialog-list-item').removeClass('active');
    $(`#danmakuSizeDialog .md-dialog-list-item[data-val="${danmakuSize}"]`).addClass('active');
    openDialog('danmakuSizeDialog');
}

function setDanmakuSize(val, label) {
    danmakuSize = val;
    $('#danmaku_size_label').text(label);
    closeDialog('danmakuSizeDialog');
}

// 设置分享码：网页只负责把码提交给本机 /action，解密与风险确认都在 APP 页面上做
function shareCode() {
    const code = ($('#share_code').val() || '').trim();
    if (!code) return;
    doAction('sharecode', { code: code });
    $('#share_code').val('');
}

function doAction(action, kv) {
    $.post('/action', { ...kv, do: action });
}

function openDialog(id) {
    $('#' + id).show();
    history.pushState({ dialog: id }, '');
}

function closeDialog(id) {
    dialogClosing = true;
    $('#' + id).hide();
    history.back();
}

function startLongPress(callback) {
    longPressTriggered = false;
    longPressTimer = setTimeout(() => {
        longPressTriggered = true;
        callback();
    }, 500);
}

function cancelLongPress() {
    if (longPressTimer) { clearTimeout(longPressTimer); longPressTimer = null; }
}

function escPath(s) {
    return s.replace(/&/g, '&amp;').replace(/"/g, '&quot;').replace(/\\/g, '\\\\').replace(/'/g, "\\'");
}

function escHtml(s) {
    return String(s).replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;').replace(/"/g, '&quot;');
}

function buildParentItem() {
    return `<a class="file-item" href="javascript:void(0)" onclick="history.back()">
    <img class="file-icon" src="${icDir}" alt="">
    <div class="file-info"><div class="file-name">..</div></div>
    </a>`;
}

function buildDirItem(name, time, path) {
    const ep = escPath(path);
    return `<a class="file-item" href="javascript:void(0)" ontouchstart="startLongPress(()=>showDelFolderDialog('${ep}',currentRoot))" ontouchmove="cancelLongPress()" ontouchend="cancelLongPress()" oncontextmenu="return false" onclick="if(!longPressTriggered)listFile('${ep}',true)">
    <img class="file-icon" src="${icDir}" alt="">
    <div class="file-info"><div class="file-name">${escHtml(name)}</div><div class="file-time">${escHtml(time)}</div></div>
    </a>`;
}

function buildFileItem(name, time, path) {
    const ep = escPath(path);
    return `<a class="file-item" href="javascript:void(0)" ontouchstart="startLongPress(()=>showDelFileDialog('${ep}'))" ontouchmove="cancelLongPress()" ontouchend="cancelLongPress()" oncontextmenu="return false" onclick="if(!longPressTriggered)selectFile('${ep}')">
    <img class="file-icon" src="${icFile}" alt="">
    <div class="file-info"><div class="file-name">${escHtml(name)}</div><div class="file-time">${escHtml(time)}</div></div>
    </a>`;
}

function addFile(node) {
    $('#file_list').append(node);
}

function selectFile(path) {
    currentFile = path;
    $("#fileUrl").text("file:/" + path);
    openDialog('fileInfoDialog');
}

function pushFile(yes) {
    closeDialog('fileInfoDialog');
    if (yes === 1) doAction('file', { path: "file:/" + currentFile });
}

function listFile(path, addHistory = false) {
    const loadingTimer = setTimeout(() => $('#loadingToast').show(), 200);
    $.get('/file' + path, function (res) {
        clearTimeout(loadingTimer);
        let info;
        try {
            info = JSON.parse(res);
        } catch (e) {
            $('#loadingToast').hide();
            warnToast('回應格式錯誤');
            return;
        }
        const parent = info.parent;
        currentRoot = path;
        currentParent = parent;
        const array = info.files;
        if (path === '' && array.length === 0) warnToast('可能沒有存儲權限');
        $('#file_list').html('');
        if (parent !== '.') addFile(buildParentItem());
        array.forEach(node => {
            if (node.dir === 1) addFile(buildDirItem(node.name, node.time, node.path));
            else addFile(buildFileItem(node.name, node.time, node.path));
        });
        if (addHistory) history.pushState(path, '');
        $('#loadingToast').hide();
    }).fail(function () {
        clearTimeout(loadingTimer);
        $('#loadingToast').hide();
        warnToast('載入失敗');
    });
}

function uploadFile() {
    $('#file_uploader').click();
}

function onFileSelected() {
    const files = $('#file_uploader')[0].files;
    if (files.length === 0) return;
    const tip = Array.from(files).map(f => f.name).join(', ');
    $('#uploadTipContent').text(tip);
    openDialog('uploadTip');
}

function confirmUpload(yes) {
    closeDialog('uploadTip');
    if (yes !== 1) return;
    const files = $('#file_uploader')[0].files;
    if (files.length === 0) return;
    const formData = new FormData();
    formData.append('path', currentRoot);
    Array.from(files).forEach((f, i) => formData.append('files-' + i, f));
    $('#loadingToast').show();
    $.ajax({
        url: '/upload',
        type: 'post',
        data: formData,
        processData: false,
        contentType: false,
        complete: function () {
            $('#loadingToast').hide();
            $('#file_uploader').val('');
            listFile(currentRoot);
        }
    });
}

function showNewFolderDialog() {
    openDialog('newFolder');
}

function confirmNewFolder(yes) {
    closeDialog('newFolder');
    const name = $('#newFolderContent').val().trim();
    $('#newFolderContent').val('');
    if (yes !== 1 || name.length === 0) return;
    $('#loadingToast').show();
    $.post('/newFolder', { path: currentRoot, name }, function () {
        $('#loadingToast').hide();
        listFile(currentRoot);
    }).fail(function () {
        $('#loadingToast').hide();
        warnToast('新增失敗');
    });
}

function showDelFolderDialog(path, refreshPath) {
    pendingDelFolder = { path, refreshPath };
    $('#delFolderContent').text('是否刪除 ' + path);
    openDialog('delFolder');
}

function confirmDelFolder(yes) {
    closeDialog('delFolder');
    if (yes !== 1 || !pendingDelFolder) { pendingDelFolder = null; return; }
    const { path, refreshPath } = pendingDelFolder;
    pendingDelFolder = null;
    $('#loadingToast').show();
    $.post('/delFolder', { path }, function () {
        $('#loadingToast').hide();
        listFile(refreshPath);
    }).fail(function () {
        $('#loadingToast').hide();
        warnToast('刪除失敗');
    });
}

function showDelFileDialog(path) {
    currentFile = path;
    $('#delFileContent').text('是否刪除 ' + path);
    openDialog('delFile');
}

function confirmDelFile(yes) {
    closeDialog('delFile');
    if (yes !== 1) return;
    $('#loadingToast').show();
    $.post('/delFile', { path: currentFile }, function () {
        $('#loadingToast').hide();
        listFile(currentRoot);
    }).fail(function () {
        $('#loadingToast').hide();
        warnToast('刪除失敗');
    });
}

function warnToast(msg) {
    $('#warnToastContent').text(msg);
    $('#warnToast').show();
    if (warnToastTimer) clearTimeout(warnToastTimer);
    warnToastTimer = setTimeout(() => { $('#warnToast').hide(); warnToastTimer = null; }, 1000);
}

// 音乐这台班子有没有上场，loadMusic() 问过服务端之后回填
let musicDisabled = true;

function showPanel(id) {
    if (Number.isInteger(id) && id === 9 && musicDisabled) id = 1;
    if (id === 10) loadAi();
    for (let i = 1; i <= 11; i++) {
        document.getElementById('panel' + i).classList.toggle('active', i === id);
        document.getElementById('tab' + i).classList.toggle('active', i === id);
    }
    if (id === 5 && document.getElementById('file_list').innerHTML === '') listFile('');
    if (id === 6) loadWebDav();
    if (id === 7) loadMoonTV();
    if (id === 9) loadMusic();
}

function loadWebDav() {
    $.get('/webdav', function (res) {
        let info;
        try {
            info = JSON.parse(res);
        } catch (e) {
            return;
        }
        $('#webdav_url').val(info.url || '');
        $('#webdav_auth').val(info.authMode == null ? '0' : String(info.authMode));
        $('#webdav_user').val(info.user || '');
        $('#webdav_pass').val(info.pass || '');
        $('#webdav_folder').val(info.folder || '');
    });
}

function loadMoonTV() {
    $.get('/moontv', function (res) {
        let info;
        try {
            info = JSON.parse(res);
        } catch (e) {
            return;
        }
        $('#moontv_url').val(info.url || '');
        $('#moontv_user').val(info.user || '');
        $('#moontv_pass').val(info.pass || '');
    });
}

function loadAi() {
    $.get('/ai', function (res) {
        let info;
        try {
            info = JSON.parse(res);
        } catch (e) {
            return;
        }
        $('#ai_name').val(info.name || '');
        $('#ai_endpoint').val(info.endpoint || '');
        $('#ai_key').val(info.key || '');
        $('#ai_model').val(info.model || '');
    });
}

function loadMusic() {
    $.get('/music', function (res) {
        let info;
        try {
            info = JSON.parse(res);
        } catch (e) {
            return;
        }
        // 音乐功能没参与编译的时候，服务端回的是 {"disabled":true}，页面上这一个入口整个藏起来
        musicDisabled = !!info.disabled;
        if (musicDisabled) {
            const tabMusic = document.getElementById('tab9');
            const panelMusic = document.getElementById('panel9');
            if (tabMusic) tabMusic.style.display = 'none';
            if (panelMusic) panelMusic.style.display = 'none';
            if (document.getElementById('panel9').classList.contains('active')) showPanel(1);
            return;
        }
        $('#music_url').val(info.url || '');
        $('#music_pass').val(info.pass || '');
        $('#music_jx').val(info.jx || '');
        $('#music_script').val(info.script || '');
    });
}

const tab = parseInt(new URLSearchParams(window.location.search).get('tab')) || 1;
history.replaceState(null, '');
showPanel(tab);

window.addEventListener('popstate', function () {
    if (dialogClosing) { dialogClosing = false; return; }
    const visible = $('.md-dialog-overlay:visible');
    if (visible.length) { visible.first().hide(); return; }
    listFile(currentParent);
});

$(function () {
    $('#keyword').on('keydown', function (e) { if (e.key === 'Enter') { this.blur(); search(); } });
    $('#push_url').on('keydown', function (e) { if (e.key === 'Enter') { this.blur(); push(); } });
    $('#danmaku_text').on('keydown', function (e) { if (e.key === 'Enter') { this.blur(); sendDanmaku(); } });
    $('#setting_name, #setting_text').on('keydown', function (e) { if (e.key === 'Enter') { this.blur(); setting(); } });
    $('#webdav_url, #webdav_user, #webdav_pass, #webdav_folder').on('keydown', function (e) { if (e.key === 'Enter') { this.blur(); webdav(); } });
    $('#moontv_url, #moontv_user, #moontv_pass').on('keydown', function (e) { if (e.key === 'Enter') { this.blur(); moontv(); } });
    $('#socks_host, #socks_port, #socks_user, #socks_pass').on('keydown', function (e) { if (e.key === 'Enter') { this.blur(); socks(); } });
    $('#ai_name, #ai_endpoint, #ai_key, #ai_model').on('keydown', function (e) { if (e.key === 'Enter') { this.blur(); ai(); } });
    $('#newFolderContent').on('keydown', function (e) { if (e.key === 'Enter') { this.blur(); confirmNewFolder(1); } });
});
