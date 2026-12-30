/* SensorLab admin console v3 - dependency-free SPA. */
(function () {
  'use strict';

  var TOKEN_KEY = 'sl.admin.scoped.token';
  var EMAIL_KEY = 'sl.admin.email';
  var token = sessionStorage.getItem(TOKEN_KEY) || '';
  var adminEmail = sessionStorage.getItem(EMAIL_KEY) || '';
  var usersCache = [];
  var devicesCache = [];
  var auditCache = [];
  var userFilter = 'all';
  var deviceFilter = 'all';
  var auditFilter = 'all';
  var currentGrantUser = null;
  var currentResetUser = null;
  var currentDetailUser = null;
  var expiryDays = 30;
  var rowMenuUser = null;
  var searchTimer = null;
  var currentPage = 'dashboard';

  var ACTION_LABELS = {
    'admin.module_approved': '批准模块申请',
    'admin.module_rejected': '拒绝模块申请',
    'admin.login': '管理员登录',
    'admin.grant': '开通授权',
    'admin.revoke': '撤销授权',
    'admin.create_user': '新建用户',
    'admin.disable': '禁用账号',
    'admin.enable': '启用账号',
    'admin.set_role': '修改角色',
    'admin.reset_password': '重置密码',
    'admin.delete_user': '删除用户',
    'admin.revoke_device': '解绑设备',
    'admin.publish_update': '发布更新',
    'admin.import_rstao': '导入旧授权',
    'auth.change_password': '修改密码',
    'auth.login': '登录',
    'admin.delete_user_via_console': '删除用户'
  };

  var PAGE_META = {
    dashboard: ['仪表盘', '平台账号、授权与设备总览'],
    requests: ['模块申请', '审批用户提交的模块权限申请'],
    users: ['用户与授权', '管理账号、开通或撤销授权、重置密码与禁用'],
    devices: ['设备管理', '查看并解绑已绑定到账号的设备'],
    audit: ['审计日志', '管理员操作记录，便于追踪授权变更'],
    updates: ['版本发布', '维护 PC / Android 客户端更新清单'],
    legacy: ['RSTao 迁移', '导入旧激活码与旧 RSA 授权']
  };

  function $(selector) { return document.querySelector(selector); }
  function $all(selector) { return Array.prototype.slice.call(document.querySelectorAll(selector)); }

  function esc(value) {
    return String(value === null || value === undefined ? '' : value)
      .replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;')
      .replace(/"/g, '&quot;').replace(/'/g, '&#39;');
  }

  function toast(message, ok) {
    var box = $('#toast');
    box.textContent = message;
    box.className = 'toast ' + (ok === false ? 'bad' : 'ok');
    box.hidden = false;
    clearTimeout(box._timer);
    box._timer = setTimeout(function () { box.hidden = true; }, 3600);
  }

  function fmt(value) {
    if (!value) { return '—'; }
    return String(value).replace('T', ' ').replace('Z', ' UTC');
  }

  function parseServerTime(value) {
    if (!value) { return null; }
    var text = String(value).replace(' ', 'T');
    if (text.indexOf('Z') < 0 && text.indexOf('+') < 0) { text += 'Z'; }
    var date = new Date(text);
    return isNaN(date.getTime()) ? null : date;
  }

  function relative(value) {
    var date = parseServerTime(value);
    if (!date) { return '—'; }
    var diff = Date.now() - date.getTime();
    if (diff < 0) { return fmt(value); }
    var minute = 60000, hour = 3600000, day = 86400000;
    if (diff < minute) { return '刚刚'; }
    if (diff < hour) { return Math.floor(diff / minute) + ' 分钟前'; }
    if (diff < day) { return Math.floor(diff / hour) + ' 小时前'; }
    if (diff < day * 7) { return Math.floor(diff / day) + ' 天前'; }
    return fmt(value).slice(0, 10);
  }

  function fmtDate(value) {
    var date = parseServerTime(value);
    if (!date) { return '—'; }
    return date.toLocaleString('zh-CN', { hour12: false });
  }

  function planBadge(ent) {
    if (!ent || !ent.licensed) { return '<span class="badge idle">未授权</span>'; }
    var map = { offline: '离线版', standard: '标准版', pro: '专业版' };
    var tone = ent.plan === 'pro' ? 'violet' : 'ok';
    return '<span class="badge ' + tone + '">' + esc(map[ent.plan] || ent.plan) + '</span>';
  }

  function initials(user) {
    var source = (user.display_name || user.email || '?').trim();
    var parts = source.split(/\s+/);
    if (parts.length >= 2 && parts[0] && parts[1]) { return (parts[0][0] + parts[1][0]).toUpperCase(); }
    return source.slice(0, 2).toUpperCase();
  }

  function api(path, options) {
    options = options || {};
    var headers = { 'Content-Type': 'application/json' };
    if (token) { headers.Authorization = 'Bearer ' + token; }
    return fetch(path, {
      method: options.method || 'GET',
      headers: headers,
      body: options.body ? JSON.stringify(options.body) : undefined
    }).then(function (response) {
      return response.text().then(function (text) {
        var data = null;
        try { data = text ? JSON.parse(text) : null; } catch (e) { data = null; }
        if (!response.ok) {
          if (response.status === 401 && path.indexOf('/v1/admin/auth/') !== 0) { logout(); }
          var detail = data && (data.detail || data.message) ? (data.detail || data.message) : ('HTTP ' + response.status);
          throw new Error(typeof detail === 'string' ? detail : JSON.stringify(detail));
        }
        return data;
      });
    });
  }

  function setAppVisible(visible) {
    $('#loginView').hidden = visible;
    $('#appView').hidden = !visible;
  }

  function logout() {
    if (token) { api('/v1/admin/auth/logout', { method: 'POST' }).catch(function () {}); }
    token = '';
    adminEmail = '';
    sessionStorage.removeItem(TOKEN_KEY);
    sessionStorage.removeItem(EMAIL_KEY);
    setAppVisible(false);
    $('#loginPassword').value = '';
  }

  function login(event) {
    event.preventDefault();
    var email = $('#loginEmail').value.trim();
    var password = $('#loginPassword').value;
    var error = $('#loginError');
    error.hidden = true;
    api('/v1/admin/auth/login', { method: 'POST', body: { email: email, password: password } })
      .then(function (data) {
        if (!data || !data.user || data.user.role !== 'admin') { throw new Error('该账号不是管理员，无法进入后台'); }
        token = data.access_token;
        $('#loginPassword').value = '';
        adminEmail = data.user.email;
        sessionStorage.setItem(TOKEN_KEY, token);
        sessionStorage.setItem(EMAIL_KEY, adminEmail);
        enterApp();
      })
      .catch(function (exc) { error.textContent = exc.message; error.hidden = false; });
  }

  function enterApp() {
    setAppVisible(true);
    $('#adminEmail').textContent = adminEmail;
    $('#adminAvatar').textContent = (adminEmail || 'A').slice(0, 1).toUpperCase();
    setPage(pageFromHash());
    window.scrollTo(0, 0);
  }

  function pageFromHash() {
    var match = /^#\/([a-z]+)$/.exec(location.hash || '');
    return match && PAGE_META[match[1]] ? match[1] : 'dashboard';
  }

  function restore() {
    if (!token) { setAppVisible(false); return; }
    api('/v1/admin/auth/me').then(function (data) {
      if (!data || !data.user || data.user.role !== 'admin') { throw new Error('not admin'); }
      adminEmail = data.user.email;
      enterApp();
    }).catch(function () { logout(); });
  }

  function setPage(page, updateHash) {
    if (!PAGE_META[page]) { page = 'dashboard'; }
    currentPage = page;
    if (updateHash !== false) {
      var hash = '#/' + page;
      if (location.hash !== hash) { history.replaceState(null, '', hash); }
    }
    $all('#nav button').forEach(function (btn) { btn.classList.toggle('active', btn.getAttribute('data-page') === page); });
    $all('.page').forEach(function (el) { el.hidden = true; });
    var target = $('#page-' + page);
    if (target) { target.hidden = false; }
    var meta = PAGE_META[page] || [page, ''];
    $('#pageTitle').textContent = meta[0];
    $('#pageDesc').textContent = meta[1];
    window.scrollTo(0, 0);
    if (page === 'dashboard') { loadDashboard(); }
    if (page === 'users') { loadUsers(); }
    if (page === 'requests') { loadModuleRequests(); }
    if (page === 'devices') { loadDevices(); }
    if (page === 'audit') { loadAudit(); }
    if (page === 'updates') { loadUpdates(); }
    hideRowMenu();
  }

  function loadModuleRequests() {
    var list = $('#moduleRequests');
    list.textContent = '加载中…';
    api('/v1/admin/module-requests').then(function (data) {
      list.textContent = data.requests.length ? '' : '暂无模块申请';
      var status = { pending: '待审核', approved: '已通过', rejected: '已拒绝', withdrawn: '已撤回' };
      data.requests.forEach(function (item) {
        var card = document.createElement('div');
        card.className = 'card module-request';
        card.innerHTML = '<h3>' + esc(item.email) + ' · ' + esc(item.feature) + '</h3><p>' +
          esc(item.purpose) + '</p><p>' + esc(status[item.status] || item.status) +
          (item.reason ? ' · ' + esc(item.reason) : '') + '</p>';
        if (item.status === 'pending') {
          var reason = document.createElement('input');
          reason.placeholder = '拒绝时必填原因';
          reason.maxLength = 500;
          card.appendChild(reason);
          [true, false].forEach(function (approved) {
            var button = document.createElement('button');
            button.className = 'btn small';
            button.textContent = approved ? '批准' : '拒绝';
            button.onclick = function () {
              if (!approved && !reason.value.trim()) { toast('请填写拒绝原因', false); return; }
              card.querySelectorAll('button').forEach(function (el) { el.disabled = true; });
              api('/v1/admin/module-requests/' + item.id + '/review', {
                method: 'POST', body: { approved: approved, reason: reason.value.trim() }
              }).then(loadModuleRequests).catch(function (error) {
                toast(error.message, false);
                card.querySelectorAll('button').forEach(function (el) { el.disabled = false; });
              });
            };
            card.appendChild(button);
          });
        }
        list.appendChild(card);
      });
    }).catch(function (error) { list.textContent = error.message; });
  }

  function setLoading(tableSelector, columns) {
    var body = $(tableSelector + ' tbody');
    if (body) { body.innerHTML = '<tr><td colspan="' + columns + '"><div class="loading">加载中</div></td></tr>'; }
  }

  /* ---------------- dashboard ---------------- */
  function loadDashboard() {
    api('/v1/admin/stats').then(function (stats) {
      var items = [
        ['用户总数', stats.users, '禁用 ' + stats.disabled_users + ' · 管理员 ' + stats.admins],
        ['已授权用户', stats.licensed_users, '在线授权，无支付'],
        ['活跃设备', stats.active_devices, '全部 ' + stats.total_devices + ' 台'],
        ['旧版授权码', stats.legacy_codes, '迁移记录 ' + stats.legacy_licenses],
        ['已发布版本', stats.updates, '客户端更新清单']
      ];
      $('#statCards').innerHTML = items.map(function (item) {
        return '<div class="stat"><div class="label">' + esc(item[0]) + '</div><div class="value">' + esc(item[1]) + '</div><div class="sub">' + esc(item[2]) + '</div></div>';
      }).join('');
      renderAuditTable(stats.recent_audit || [], '#recentAuditTable');
    }).catch(function (exc) { toast(exc.message, false); });
  }

  /* ---------------- users ---------------- */
  function loadUsers() {
    var query = $('#userSearch').value.trim();
    setLoading('#usersTable', 6);
    api('/v1/admin/users?limit=200&query=' + encodeURIComponent(query)).then(function (data) {
      usersCache = data.users || [];
      renderUsers();
    }).catch(function (exc) {
      $('#usersTable tbody').innerHTML = '<tr><td colspan="6" class="empty">' + esc(exc.message) + '</td></tr>';
    });
  }

  function renderUsers() {
    var rows = usersCache.filter(function (user) {
      var ent = user.entitlement || {};
      if (userFilter === 'licensed') { return ent.licensed; }
      if (userFilter === 'unlicensed') { return !ent.licensed; }
      if (userFilter === 'disabled') { return user.disabled; }
      if (userFilter === 'admin') { return user.role === 'admin'; }
      return true;
    });
    var html = rows.map(function (user) {
      var ent = user.entitlement || {};
      var expiry = ent.licensed ? (ent.expires_at ? '到期 ' + esc(fmtDate(ent.expires_at)) : '长期有效') : '未开通';
      var expiryClass = ent.expires_at && parseServerTime(ent.expires_at) && parseServerTime(ent.expires_at).getTime() < Date.now() ? 'style="color:var(--warn)"' : '';
      var role = user.role === 'admin' ? '<span class="badge warn">管理员</span>' : '<span class="badge idle">用户</span>';
      var status = user.disabled ? '<span class="badge bad">已禁用</span>' : '<span class="badge ok">正常</span>';
      return '<tr>' +
        '<td><div class="user-cell"><div class="avatar">' + esc(initials(user)) + '</div><div class="meta"><div class="email">' + esc(user.email) + '</div><div class="name">' + esc(user.display_name || '未设置显示名') + '</div></div></div></td>' +
        '<td>' + role + '</td>' +
        '<td><div class="plan-line">' + planBadge(ent) + '<small ' + expiryClass + '>' + expiry + '</small></div></td>' +
        '<td>' + esc(user.devices_count || 0) + '</td>' +
        '<td>' + status + '</td>' +
        '<td><div class="actions-cell">' +
          '<button class="btn primary small" data-action="grant" data-id="' + user.id + '">' + (ent.licensed ? '调整授权' : '开通授权') + '</button>' +
          '<button class="btn ghost small" data-action="detail" data-id="' + user.id + '">详情</button>' +
          '<button class="more-btn" data-action="more" data-id="' + user.id + '" aria-label="更多操作">⋯</button>' +
        '</div></td></tr>';
    });
    $('#usersTable tbody').innerHTML = html.length ? html.join('') : '<tr><td colspan="6" class="empty">没有符合条件的用户</td></tr>';
    $('#userCount').textContent = '显示 ' + rows.length + ' / ' + usersCache.length + ' 个用户 · 按创建时间倒序';
  }

  function openRowMenu(anchor, user) {
    var menu = $('#rowMenu');
    rowMenuUser = user;
    var items = [
      ['detail', '查看详情', ''],
      ['reset', '重置密码', ''],
      ['role', user.role === 'admin' ? '取消管理员' : '设为管理员', ''],
      ['disable', user.disabled ? '启用账号' : '禁用账号', ''],
      ['delete', '删除用户', 'danger']
    ];
    menu.innerHTML = items.map(function (item) {
      return '<button data-menu-action="' + item[0] + '" class="' + item[2] + '">' + item[1] + '</button>';
    }).join('');
    var rect = anchor.getBoundingClientRect();
    menu.hidden = false;
    var menuWidth = 176;
    var left = Math.min(rect.right - menuWidth, window.innerWidth - menuWidth - 10);
    var top = rect.bottom + 6;
    if (top + 220 > window.innerHeight) { top = Math.max(10, rect.top - 220); }
    menu.style.left = Math.max(10, left) + 'px';
    menu.style.top = top + 'px';
  }

  function hideRowMenu() {
    $('#rowMenu').hidden = true;
    rowMenuUser = null;
  }

  function userById(id) {
    return usersCache.filter(function (u) { return String(u.id) === String(id); })[0] || null;
  }

  function openGrant(user) {
    currentGrantUser = user;
    $('#grantUser').textContent = (user.email || '') + (user.display_name ? ' · ' + user.display_name : '');
    var form = $('#grantForm');
    form.reset();
    var ent = user.entitlement || {};
    var plan = ent.plan === 'pro' ? 'pro' : (ent.plan === 'offline' ? 'offline' : 'standard');
    var radio = form.querySelector('input[name=grantPlan][value=' + plan + ']');
    if (radio) { radio.checked = true; }
    if (ent.licensed) {
      $all('#grantForm .chip-check input').forEach(function (box) { box.checked = (ent.features || []).indexOf(box.value) >= 0; });
    }
    var existingExpiry = parseServerTime(ent.expires_at);
    setExpiryPreset(ent.licensed ? 0 : 30);
    if (existingExpiry) { $('#grantExpiry').value = localDatetimeValue(existingExpiry.getTime()); }
    $('#grantDialog').showModal();
    setTimeout(function () { $('#grantNote').focus(); }, 30);
  }

  function setExpiryPreset(days) {
    expiryDays = days;
    $all('#expiryPresets button').forEach(function (btn) {
      btn.classList.toggle('active', Number(btn.getAttribute('data-days')) === Number(days));
    });
    $('#grantExpiry').value = '';
    $('#grantExpiry').disabled = false;
  }

  function localDatetimeValue(ms) {
    var d = new Date(ms);
    function pad(n) { return n < 10 ? '0' + n : String(n); }
    return d.getFullYear() + '-' + pad(d.getMonth() + 1) + '-' + pad(d.getDate()) + 'T' + pad(d.getHours()) + ':' + pad(d.getMinutes());
  }

  function submitGrant(event) {
    event.preventDefault();
    if (!currentGrantUser) { return; }
    var planInput = $('#grantForm').querySelector('input[name=grantPlan]:checked');
    var features = $all('#grantForm .chip-check input:checked').map(function (el) { return el.value; });
    var expiry = $('#grantExpiry').value;
    var expiresAt = null;
    if (expiry) {
      var parsed = new Date(expiry);
      if (!isNaN(parsed.getTime())) { expiresAt = parsed.toISOString(); }
    } else if (expiryDays > 0) {
      expiresAt = new Date(Date.now() + expiryDays * 86400000).toISOString();
    }
    api('/v1/admin/users/' + currentGrantUser.id + '/grant', {
      method: 'POST',
      body: { plan: planInput ? planInput.value : 'standard', features: features, replace: true, expires_at: expiresAt, note: $('#grantNote').value.trim() }
    }).then(function () {
      $('#grantDialog').close();
      toast('已保存模块权限：' + (currentGrantUser.email || currentGrantUser.id));
      loadUsers();
      if ($('#detailDialog').open) { openDetail(currentGrantUser.id); }
    }).catch(function (exc) { toast(exc.message, false); });
  }

  function userAction(action, user) {
    if (action === 'grant') { openGrant(user); return; }
    if (action === 'detail') { openDetail(user.id); return; }
    if (action === 'reset') { openReset(user); return; }
    if (action === 'disable') {
      if (user.disabled) {
        api('/v1/admin/users/' + user.id + '/disable', { method: 'POST', body: { disabled: false } })
          .then(function () { toast('账号已启用'); loadUsers(); }).catch(function (exc) { toast(exc.message, false); });
        return;
      }
      if (!confirm('确认禁用 ' + user.email + '？该账号将无法登录，且登录会话立即失效。')) { return; }
      api('/v1/admin/users/' + user.id + '/disable', { method: 'POST', body: { disabled: true, reason: 'admin console' } })
        .then(function () { toast('账号已禁用'); loadUsers(); }).catch(function (exc) { toast(exc.message, false); });
      return;
    }
    if (action === 'role') {
      var next = user.role === 'admin' ? 'user' : 'admin';
      if (!confirm('确认将 ' + user.email + ' 的' + (next === 'admin' ? '设为管理员' : '取消管理员') + '？')) { return; }
      api('/v1/admin/users/' + user.id + '/role', { method: 'POST', body: { role: next } })
        .then(function () { toast('角色已更新'); loadUsers(); }).catch(function (exc) { toast(exc.message, false); });
      return;
    }
    if (action === 'delete') {
      if (!confirm('确认永久删除 ' + user.email + '？其授权与设备记录会一并删除，此操作不可恢复。')) { return; }
      api('/v1/admin/users/' + user.id + '/delete', { method: 'POST' })
        .then(function () { toast('用户已删除'); loadUsers(); }).catch(function (exc) { toast(exc.message, false); });
    }
  }

  /* ---------------- detail drawer ---------------- */
  function openDetail(id) {
    api('/v1/admin/users/' + id).then(function (data) {
      var user = data.user || {};
      currentDetailUser = user;
      var entitlements = data.entitlements || [];
      var devices = data.devices || [];
      var entHtml = entitlements.map(function (ent) {
        var active = !ent.revoked_at && (!ent.expires_at || (parseServerTime(ent.expires_at) && parseServerTime(ent.expires_at).getTime() > Date.now()));
        var features = [];
        try { features = JSON.parse(ent.features || '[]'); } catch (e) { features = []; }
        return '<div class="ent-item"><div class="top"><div>' + planBadge({ licensed: active, plan: ent.plan }) + ' <span class="muted">#' + ent.id + '</span></div><div>' + (active ? '<span class="badge ok">生效中</span>' : '<span class="badge idle">已失效</span>') + '</div></div>' +
          '<div class="muted">到期：' + esc(ent.expires_at ? fmtDate(ent.expires_at) : '长期') + ' · 来源：' + esc(ent.source || '—') + '</div>' +
          '<div class="chips">' + features.map(function (f) { return '<span class="chip">' + esc(f) + '</span>'; }).join('') + '</div></div>';
      }).join('');
      var devHtml = devices.map(function (dev) {
        return '<div class="device-item"><div><strong>' + esc(dev.name || '未命名设备') + '</strong><div class="muted">' + esc(dev.platform) + ' · ' + relative(dev.last_seen_at) + '</div></div>' +
          (dev.revoked ? '<span class="badge idle">已解绑</span>' : '<button class="btn ghost small" data-detail-unbind="' + dev.id + '">解绑</button>') + '</div>';
      }).join('');
      var status = user.disabled ? '<span class="badge bad">已禁用</span>' : '<span class="badge ok">正常</span>';
      var role = user.role === 'admin' ? '<span class="badge warn">管理员</span>' : '<span class="badge idle">用户</span>';
      $('#detailContent').innerHTML =
        '<div class="detail-head"><div class="avatar lg">' + esc(initials(user)) + '</div><div><h4>' + esc(user.display_name || user.email) + '</h4><p>' + esc(user.email) + ' · ' + role + ' ' + status + '</p></div></div>' +
        '<div class="detail-actions">' +
          '<button class="btn primary small" data-detail-action="grant">开通 / 调整授权</button>' +
          '<button class="btn ghost small" data-detail-action="reset">重置密码</button>' +
          '<button class="btn ghost small" data-detail-action="disable">' + (user.disabled ? '启用账号' : '禁用账号') + '</button>' +
        '</div>' +
        '<div class="detail-section"><h5>授权记录（' + entitlements.length + '）</h5>' + (entHtml || '<p class="hint">暂无授权记录</p>') + '</div>' +
        '<div class="detail-section"><h5>设备（' + devices.length + '）</h5>' + (devHtml || '<p class="hint">暂无设备</p>') + '</div>' +
        '<p class="hint">用户 ID：' + esc(user.id) + ' · 注册时间：' + esc(fmtDate(user.created_at)) + '</p>';
      var detailDialog = $('#detailDialog');
      if (!detailDialog.open) { detailDialog.showModal(); }
    }).catch(function (exc) { toast(exc.message, false); });
  }

  function openReset(user) {
    currentResetUser = user;
    $('#resetUser').textContent = user.email || ('#' + user.id);
    $('#resetPassword').value = generatePassword();
    $('#resetPasswordDialog').showModal();
  }

  function submitReset(event) {
    event.preventDefault();
    if (!currentResetUser) { return; }
    api('/v1/admin/users/' + currentResetUser.id + '/reset-password', {
      method: 'POST', body: { new_password: $('#resetPassword').value }
    }).then(function () {
      $('#resetPasswordDialog').close();
      toast('密码已重置：' + (currentResetUser.email || currentResetUser.id));
    }).catch(function (exc) { toast(exc.message, false); });
  }

  function generatePassword() {
    var alphabet = 'ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnpqrstuvwxyz23456789';
    var out = [];
    for (var i = 0; i < 12; i++) { out.push(alphabet.charAt(Math.floor(Math.random() * alphabet.length))); }
    return out.join('') + '!7';
  }

  /* ---------------- create user ---------------- */
  function createUser(event) {
    event.preventDefault();
    api('/v1/admin/users', {
      method: 'POST',
      body: {
        email: $('#cuEmail').value.trim(),
        password: $('#cuPassword').value,
        display_name: $('#cuName').value.trim(),
        role: $('#cuRole').value
      }
    }).then(function (data) {
      $('#createUserDialog').close();
      toast('用户已创建：' + data.user.email);
      loadUsers();
    }).catch(function (exc) { toast(exc.message, false); });
  }

  /* ---------------- devices ---------------- */
  function loadDevices() {
    var query = $('#deviceSearch').value.trim();
    setLoading('#devicesTable', 6);
    api('/v1/admin/devices?limit=300&query=' + encodeURIComponent(query)).then(function (data) {
      devicesCache = data.devices || [];
      renderDevices();
    }).catch(function (exc) {
      $('#devicesTable tbody').innerHTML = '<tr><td colspan="6" class="empty">' + esc(exc.message) + '</td></tr>';
    });
  }

  function renderDevices() {
    var rows = devicesCache.filter(function (dev) {
      if (deviceFilter === 'active') { return !dev.revoked; }
      if (deviceFilter === 'revoked') { return dev.revoked; }
      return true;
    });
    var html = rows.map(function (dev) {
      var user = { email: dev.user_email, display_name: dev.user_name || '' };
      return '<tr>' +
        '<td><div class="user-cell"><div class="avatar">' + esc(initials(user)) + '</div><div class="meta"><div class="email">' + esc(dev.user_email) + '</div><div class="name">' + esc(dev.user_name || '') + '</div></div></div></td>' +
        '<td><strong>' + esc(dev.name || '未命名设备') + '</strong><div class="muted">' + esc((dev.fingerprint_hash || '').slice(0, 16)) + '…</div></td>' +
        '<td><span class="badge idle">' + esc(dev.platform) + '</span></td>' +
        '<td title="' + esc(fmt(dev.last_seen_at)) + '">' + relative(dev.last_seen_at) + '</td>' +
        '<td>' + (dev.revoked ? '<span class="badge bad">已解绑</span>' : '<span class="badge ok">已绑定</span>') + '</td>' +
        '<td><div class="actions-cell">' + (dev.revoked ? '' : '<button class="btn ghost small" data-action="unbind" data-id="' + dev.id + '">解绑</button>') + '</div></td></tr>';
    });
    $('#devicesTable tbody').innerHTML = html.length ? html.join('') : '<tr><td colspan="6" class="empty">没有符合条件的设备</td></tr>';
    $('#deviceCount').textContent = '显示 ' + rows.length + ' / ' + devicesCache.length + ' 台设备';
  }

  /* ---------------- audit ---------------- */
  function loadAudit() {
    setLoading('#auditTable', 5);
    api('/v1/admin/audit?limit=200').then(function (data) {
      auditCache = data.logs || [];
      renderAudit();
    }).catch(function (exc) {
      $('#auditTable tbody').innerHTML = '<tr><td colspan="5" class="empty">' + esc(exc.message) + '</td></tr>';
    });
  }

  function actionGroup(action) {
    if (action.indexOf('grant') >= 0 || action.indexOf('revoke') >= 0) { return 'grant'; }
    if (action.indexOf('device') >= 0) { return 'device'; }
    if (action.indexOf('update') >= 0 || action.indexOf('rstao') >= 0) { return 'update'; }
    return 'user';
  }

  function renderAuditTable(logs, selector) {
    var body = $(selector + ' tbody');
    if (!body) { return; }
    var rows = logs.map(function (row) {
      return '<tr><td title="' + esc(fmt(row.created_at)) + '">' + relative(row.created_at) + '</td>' +
        '<td>' + esc(ACTION_LABELS[row.action] || row.action) + '</td>' +
        '<td>' + esc(row.actor_email || '—') + '</td>' +
        '<td>' + esc(row.target_email || '—') + '</td>' +
        (selector === '#auditTable' ? '<td class="muted" title="' + esc(row.payload || '') + '">' + esc((row.payload || '').slice(0, 80)) + '</td>' : '') +
        '</tr>';
    });
    body.innerHTML = rows.length ? rows.join('') : '<tr><td colspan="' + (selector === '#auditTable' ? 5 : 4) + '" class="empty">暂无操作记录</td></tr>';
  }

  function renderAudit() {
    var rows = auditCache.filter(function (row) { return auditFilter === 'all' || actionGroup(row.action) === auditFilter; });
    renderAuditTable(rows, '#auditTable');
    $('#auditCount').textContent = '显示 ' + rows.length + ' / ' + auditCache.length + ' 条日志';
  }

  /* ---------------- updates ---------------- */
  function loadUpdates() {
    api('/v1/admin/updates').then(function (data) {
      var rows = (data.updates || []).map(function (row) {
        return '<tr><td>' + esc(row.platform) + '</td><td>' + esc(row.channel) + '</td><td><strong>' + esc(row.version) + '</strong></td><td>' + relative(row.published_at) + '</td><td>' + esc(row.notes || '—') + '</td></tr>';
      });
      $('#updatesTable tbody').innerHTML = rows.length ? rows.join('') : '<tr><td colspan="5" class="empty">暂无发布</td></tr>';
    }).catch(function (exc) { toast(exc.message, false); });
  }

  function publishUpdate(event) {
    event.preventDefault();
    api('/v1/admin/updates', {
      method: 'POST',
      body: {
        platform: $('#upPlatform').value,
        channel: $('#upChannel').value,
        version: $('#upVersion').value.trim(),
        url: $('#upUrl').value.trim(),
        sha256: $('#upSha').value.trim(),
        notes: $('#upNotes').value.trim()
      }
    }).then(function () {
      toast('更新已发布');
      $('#updateForm').reset();
      loadUpdates();
    }).catch(function (exc) { toast(exc.message, false); });
  }

  function importLegacy(event) {
    event.preventDefault();
    api('/v1/admin/import-rstao', { method: 'POST', body: { path: $('#legacyPath').value.trim() } })
      .then(function (data) {
        var preview = $('#legacyResult');
        preview.hidden = false;
        preview.textContent = JSON.stringify(data.stats, null, 2);
        toast('导入完成');
        loadDashboard();
      }).catch(function (exc) { toast(exc.message, false); });
  }

  /* ---------------- events ---------------- */
  function bindEvents() {
    $('#loginForm').addEventListener('submit', login);
    $('#logoutBtn').addEventListener('click', logout);
    $('#togglePassword').addEventListener('click', function () {
      var input = $('#loginPassword');
      var showing = input.type === 'text';
      input.type = showing ? 'password' : 'text';
      this.textContent = showing ? '显示' : '隐藏';
    });
    $('#nav').addEventListener('click', function (event) {
      var btn = event.target.closest('button[data-page]');
      if (btn) { setPage(btn.getAttribute('data-page')); }
    });
    $all('[data-goto]').forEach(function (btn) {
      btn.addEventListener('click', function () { setPage(btn.getAttribute('data-goto')); });
    });
    $('#refreshBtn').addEventListener('click', function () {
      var active = $('#nav button.active');
      setPage(active ? active.getAttribute('data-page') : 'dashboard');
    });
    $('#quickCreateUser').addEventListener('click', function () { openCreateUser(); });
    $('#createUserBtn').addEventListener('click', function () { openCreateUser(); });
    $('#reloadUsersBtn').addEventListener('click', loadUsers);
    $('#reloadDevicesBtn').addEventListener('click', loadDevices);
    $('#reloadAuditBtn').addEventListener('click', loadAudit);

    $('#userSearch').addEventListener('input', function () {
      clearTimeout(searchTimer);
      searchTimer = setTimeout(loadUsers, 300);
    });
    $('#deviceSearch').addEventListener('input', function () {
      clearTimeout(searchTimer);
      searchTimer = setTimeout(loadDevices, 300);
    });

    $('#userFilters').addEventListener('click', function (event) {
      var btn = event.target.closest('button[data-filter]');
      if (!btn) { return; }
      userFilter = btn.getAttribute('data-filter');
      $all('#userFilters button').forEach(function (b) { b.classList.toggle('active', b === btn); });
      renderUsers();
    });
    $('#deviceFilters').addEventListener('click', function (event) {
      var btn = event.target.closest('button[data-filter]');
      if (!btn) { return; }
      deviceFilter = btn.getAttribute('data-filter');
      $all('#deviceFilters button').forEach(function (b) { b.classList.toggle('active', b === btn); });
      renderDevices();
    });
    $('#auditFilters').addEventListener('click', function (event) {
      var btn = event.target.closest('button[data-filter]');
      if (!btn) { return; }
      auditFilter = btn.getAttribute('data-filter');
      $all('#auditFilters button').forEach(function (b) { b.classList.toggle('active', b === btn); });
      renderAudit();
    });

    $('#usersTable').addEventListener('click', function (event) {
      var btn = event.target.closest('button[data-action]');
      if (!btn) { return; }
      var user = userById(btn.getAttribute('data-id'));
      if (!user) { return; }
      var action = btn.getAttribute('data-action');
      if (action === 'more') { openRowMenu(btn, user); return; }
      hideRowMenu();
      userAction(action, user);
    });
    $('#devicesTable').addEventListener('click', function (event) {
      var btn = event.target.closest('button[data-action=unbind]');
      if (!btn) { return; }
      var id = btn.getAttribute('data-id');
      if (!confirm('确认解绑设备 #' + id + '？')) { return; }
      api('/v1/admin/devices/' + id + '/unbind', { method: 'POST' })
        .then(function () { toast('设备已解绑'); loadDevices(); }).catch(function (exc) { toast(exc.message, false); });
    });
    $('#rowMenu').addEventListener('click', function (event) {
      var btn = event.target.closest('button[data-menu-action]');
      if (!btn || !rowMenuUser) { return; }
      var user = rowMenuUser;
      var action = btn.getAttribute('data-menu-action');
      hideRowMenu();
      userAction(action, user);
    });
    document.addEventListener('click', function (event) {
      if (!event.target.closest('#rowMenu') && !event.target.closest('button[data-action=more]')) { hideRowMenu(); }
    });
    document.addEventListener('scroll', hideRowMenu, true);
    document.addEventListener('keydown', function (event) { if (event.key === 'Escape') { hideRowMenu(); } });

    $('#grantForm').addEventListener('submit', submitGrant);
    $('#createUserForm').addEventListener('submit', createUser);
    $('#resetPasswordForm').addEventListener('submit', submitReset);
    $('#updateForm').addEventListener('submit', publishUpdate);
    $('#legacyForm').addEventListener('submit', importLegacy);

    $('#genPassword').addEventListener('click', function () { $('#cuPassword').value = generatePassword(); });
    $('#genResetPassword').addEventListener('click', function () { $('#resetPassword').value = generatePassword(); });

    $('#expiryPresets').addEventListener('click', function (event) {
      var btn = event.target.closest('button[data-days]');
      if (!btn) { return; }
      var days = Number(btn.getAttribute('data-days'));
      setExpiryPreset(days);
    });
    $('#grantExpiry').addEventListener('input', function () {
      if (this.value) {
        $all('#expiryPresets button').forEach(function (b) { b.classList.remove('active'); });
      }
    });

    $('#detailContent').addEventListener('click', function (event) {
      var grantBtn = event.target.closest('[data-detail-action=grant]');
      if (grantBtn && currentDetailUser) { openGrant(userById(currentDetailUser.id) || currentDetailUser); return; }
      var resetBtn = event.target.closest('[data-detail-action=reset]');
      if (resetBtn && currentDetailUser) { openReset(currentDetailUser); return; }
      var disableBtn = event.target.closest('[data-detail-action=disable]');
      if (disableBtn && currentDetailUser) { userAction('disable', currentDetailUser); return; }
      var unbind = event.target.closest('[data-detail-unbind]');
      if (unbind && currentDetailUser) {
        var deviceId = unbind.getAttribute('data-detail-unbind');
        if (!confirm('确认解绑设备 #' + deviceId + '？')) { return; }
        api('/v1/admin/devices/' + deviceId + '/unbind', { method: 'POST' })
          .then(function () { toast('设备已解绑'); openDetail(currentDetailUser.id); loadUsers(); })
          .catch(function (exc) { toast(exc.message, false); });
      }
    });

    $all('[data-close]').forEach(function (btn) {
      btn.addEventListener('click', function () { btn.closest('dialog').close(); });
    });
    $all('dialog').forEach(function (dialog) {
      dialog.addEventListener('click', function (event) { if (event.target === dialog) { dialog.close(); } });
    });
  }

  function openCreateUser() {
    $('#createUserForm').reset();
    $('#cuPassword').value = generatePassword();
    $('#createUserDialog').showModal();
    setTimeout(function () { $('#cuEmail').focus(); }, 30);
  }

  window.addEventListener('hashchange', function () {
    if (!$('#appView').hidden) { setPage(pageFromHash(), false); }
  });

  document.addEventListener('DOMContentLoaded', function () {
    bindEvents();
    restore();
  });
})();
