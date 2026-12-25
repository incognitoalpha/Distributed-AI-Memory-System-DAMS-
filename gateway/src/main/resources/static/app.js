(function () {
  'use strict';

  const STORAGE_KEY = 'dams.session.v1';
  const PUBLIC_AUTH_PATHS = new Set(['/auth/register', '/auth/login', '/auth/refresh', '/auth/logout', '/auth/health']);

  const state = {
    accessToken: null,
    refreshToken: null,
    user: null,
    tenant: null,
    refreshing: null
  };

  const $ = (id) => document.getElementById(id);
  const $$ = (selector) => Array.from(document.querySelectorAll(selector));

  function uuid() {
    if (window.crypto && typeof window.crypto.randomUUID === 'function') {
      return window.crypto.randomUUID();
    }
    return 'xxxxxxxx-xxxx-4xxx-yxxx-xxxxxxxxxxxx'.replace(/[xy]/g, (c) => {
      const r = (Math.random() * 16) | 0;
      const v = c === 'x' ? r : (r & 0x3) | 0x8;
      return v.toString(16);
    });
  }

  function loadSession() {
    try {
      const raw = localStorage.getItem(STORAGE_KEY);
      if (!raw) return;
      const parsed = JSON.parse(raw);
      state.accessToken = parsed.accessToken || null;
      state.refreshToken = parsed.refreshToken || null;
      state.user = parsed.user || null;
      state.tenant = parsed.tenant || null;
    } catch (e) {
      // Ignore corrupted session storage
    }
  }

  function persistSession() {
    try {
      localStorage.setItem(STORAGE_KEY, JSON.stringify({
        accessToken: state.accessToken,
        refreshToken: state.refreshToken,
        user: state.user,
        tenant: state.tenant
      }));
    } catch (e) {
      // Storage may be unavailable
    }
  }

  function clearSession() {
    state.accessToken = null;
    state.refreshToken = null;
    state.user = null;
    state.tenant = null;
    try { localStorage.removeItem(STORAGE_KEY); } catch (e) { /* ignore */ }
    renderAuthState();
  }

  function saveAuth(data) {
    if (!data) return;
    state.accessToken = data.accessToken || state.accessToken;
    state.refreshToken = data.refreshToken || state.refreshToken;
    if (data.user) state.user = data.user;
    if (data.tenant) state.tenant = data.tenant;
    persistSession();
    renderAuthState();
  }

  function toast(message, kind) {
    const el = $('toast');
    if (!el) return;
    el.textContent = message;
    el.className = 'toast ' + (kind || 'ok');
    clearTimeout(toast._timer);
    toast._timer = setTimeout(() => { el.className = 'toast hidden'; }, 4200);
  }

  function pretty(data) {
    if (data === null || data === undefined) return '—';
    if (typeof data === 'string') return data;
    return JSON.stringify(data, null, 2);
  }

  function setOut(id, data) {
    const el = $(id);
    if (el) el.textContent = pretty(data);
  }

  function errorMessage(err) {
    const data = err && err.data;
    if (data && typeof data === 'object') {
      return data.message || data.error || (data.errorCode ? data.errorCode + ': ' + data.message : null) || err.message;
    }
    return (err && err.message) || 'Request failed';
  }

  function authHeaders(extra) {
    const headers = Object.assign({ 'Content-Type': 'application/json' }, extra || {});
    if (state.accessToken) headers['Authorization'] = 'Bearer ' + state.accessToken;
    return headers;
  }

  async function refreshTokens() {
    if (!state.refreshToken) {
      throw new Error('No refresh token available');
    }
    if (state.refreshing) return state.refreshing;
    state.refreshing = (async () => {
      try {
        const res = await fetch('/auth/refresh', {
          method: 'POST',
          headers: { 'Content-Type': 'application/json' },
          body: JSON.stringify({ refreshToken: state.refreshToken })
        });
        const text = await res.text();
        let data = null;
        try { data = text ? JSON.parse(text) : null; } catch (e) { data = text; }
        if (!res.ok) {
          const err = new Error((data && data.message) || 'Refresh failed');
          err.status = res.status;
          err.data = data;
          throw err;
        }
        saveAuth(data);
        return data;
      } finally {
        state.refreshing = null;
      }
    })();
    return state.refreshing;
  }

  async function api(path, options, allowRetry) {
    const opts = Object.assign({ method: 'GET' }, options || {});
    const retry = allowRetry !== false;
    const headers = authHeaders(opts.headers);
    let res;
    try {
      res = await fetch(path, Object.assign({}, opts, { headers: headers }));
    } catch (networkErr) {
      const err = new Error('Network error: is the gateway running on port 8080?');
      err.data = { message: err.message };
      throw err;
    }

    if (res.status === 401 && retry && state.refreshToken && !PUBLIC_AUTH_PATHS.has(path)) {
      try {
        await refreshTokens();
        return api(path, options, false);
      } catch (refreshErr) {
        clearSession();
        toast('Session expired. Please sign in again.', 'err');
        throw refreshErr;
      }
    }

    const text = await res.text();
    let data = null;
    if (text) {
      try { data = JSON.parse(text); } catch (e) { data = text; }
    }
    if (!res.ok) {
      const err = new Error((data && typeof data === 'object' && (data.message || data.error)) || ('Request failed with ' + res.status));
      err.status = res.status;
      err.data = data;
      throw err;
    }
    return data;
  }

  function renderAuthState() {
    const pill = $('auth-pill');
    const signedIn = Boolean(state.accessToken && state.user);
    if (pill) {
      if (signedIn) {
        pill.textContent = (state.user.displayName || state.user.email) + ' · ' + (state.tenant ? state.tenant.name : 'workspace');
        pill.className = 'pill pill-auth';
      } else {
        pill.textContent = state.accessToken ? 'Signed in' : 'Not signed in';
        pill.className = 'pill ' + (state.accessToken ? 'pill-auth' : 'pill-anon');
      }
    }
    const summary = signedIn
      ? [
          'User:    ' + (state.user.displayName || '—') + ' <' + state.user.email + '>',
          'User ID: ' + state.user.userId,
          'Tenant:  ' + (state.tenant ? state.tenant.name + ' (' + state.tenant.slug + ')' : '—'),
          'Tenant ID: ' + state.user.tenantId,
          'Roles:   ' + (state.user.roles || []).join(', '),
          'Access token: ' + (state.accessToken ? 'present (expires in ~' + '60 min' + ')' : 'none'),
          'Refresh token: ' + (state.refreshToken ? 'present (single-use, rotates on refresh)' : 'none')
        ].join('\n')
      : (state.accessToken ? 'Access token loaded. Use "GET /auth/me" to load the profile.' : 'No active session. Register a workspace or sign in.');
    if ($('overview-session')) $('overview-session').textContent = summary;
    if ($('auth-session')) $('auth-session').textContent = summary;
  }

  function go(tab) {
    $$('.nav-btn').forEach((btn) => btn.classList.toggle('active', btn.dataset.tab === tab));
    $$('.panel').forEach((panel) => panel.classList.toggle('active', panel.id === 'panel-' + tab));
  }

  function handleError(err, outId) {
    const message = errorMessage(err);
    toast(message, 'err');
    if (outId && $(outId)) setOut(outId, { error: message, status: err && err.status, details: err && err.data });
  }

  function attachForm(id, handler) {
    const form = $(id);
    if (!form) return;
    form.addEventListener('submit', async (event) => {
      event.preventDefault();
      const submit = form.querySelector('button[type="submit"]');
      if (submit) submit.disabled = true;
      try {
        await handler(new FormData(form), form);
      } finally {
        if (submit) submit.disabled = false;
      }
    });
  }

  function attachClick(id, handler) {
    const btn = $(id);
    if (!btn) return;
    btn.addEventListener('click', async () => {
      btn.disabled = true;
      try {
        await handler();
      } finally {
        btn.disabled = false;
      }
    });
  }

  // ---------- Auth ----------

  attachForm('form-register', async (fd) => {
    try {
      const payload = {
        tenantName: fd.get('tenantName'),
        email: fd.get('email'),
        password: fd.get('password')
      };
      if (fd.get('displayName')) payload.displayName = fd.get('displayName');
      const data = await api('/auth/register', { method: 'POST', body: JSON.stringify(payload) }, false);
      saveAuth(data);
      setOut('out-auth', data);
      toast('Workspace created. Welcome, ' + (data.user.displayName || data.user.email) + '!', 'ok');
      go('memories');
      await listMemories();
    } catch (err) {
      handleError(err, 'out-auth');
    }
  });

  attachForm('form-login', async (fd) => {
    try {
      const data = await api('/auth/login', {
        method: 'POST',
        body: JSON.stringify({ email: fd.get('email'), password: fd.get('password') })
      }, false);
      saveAuth(data);
      setOut('out-auth', data);
      toast('Signed in as ' + (data.user.displayName || data.user.email), 'ok');
      go('memories');
      await listMemories();
    } catch (err) {
      handleError(err, 'out-auth');
    }
  });

  async function loadMe() {
    const me = await api('/auth/me');
    state.user = Object.assign({}, state.user || {}, {
      userId: me.userId,
      tenantId: me.tenantId,
      email: me.email,
      displayName: me.displayName,
      roles: me.roles,
      active: me.active,
      createdAt: me.createdAt
    });
    state.tenant = me.tenant || state.tenant;
    persistSession();
    renderAuthState();
    setOut('out-auth', me);
    return me;
  }

  attachClick('btn-me', async () => {
    try { await loadMe(); toast('Loaded /auth/me', 'ok'); } catch (err) { handleError(err, 'out-auth'); }
  });
  attachClick('btn-overview-me', async () => {
    try { await loadMe(); toast('Loaded /auth/me', 'ok'); } catch (err) { handleError(null); }
  });

  async function doRefresh() {
    try {
      const data = await refreshTokens();
      setOut('out-auth', data);
      toast('Tokens rotated. Store the new refresh token.', 'ok');
    } catch (err) {
      handleError(err, 'out-auth');
    }
  }
  attachClick('btn-refresh-token', doRefresh);
  attachClick('btn-refresh-token-2', doRefresh);

  attachClick('btn-logout', async () => {
    try {
      if (state.refreshToken) {
        await api('/auth/logout', { method: 'POST', body: JSON.stringify({ refreshToken: state.refreshToken }) }, false);
      }
    } catch (e) {
      // Logout is idempotent; clear locally regardless.
    }
    clearSession();
    toast('Signed out', 'ok');
    go('auth');
  });

  attachClick('btn-logout-all', async () => {
    try {
      const res = await api('/auth/logout-all', { method: 'POST' });
      setOut('out-auth', res);
      clearSession();
      toast('All sessions revoked', 'ok');
    } catch (err) {
      handleError(err, 'out-auth');
    }
  });

  // ---------- Memories ----------

  let currentMemories = [];

  function renderMemories(memories) {
    const container = $('memory-list');
    if (!container) return;
    currentMemories = memories || [];
    if (!currentMemories.length) {
      container.innerHTML = '<div class="muted">No memories yet. Create one above.</div>';
      container.classList.add('muted');
      return;
    }
    container.classList.remove('muted');
    container.innerHTML = '';
    currentMemories.forEach((m) => {
      const item = document.createElement('div');
      item.className = 'item';
      const content = document.createElement('div');
      content.textContent = m.content;
      const meta = document.createElement('div');
      meta.className = 'meta';
      const parts = [
        (m.memoryType || '') + ' · v' + (m.version || 1),
        'importance ' + (typeof m.importanceScore === 'number' ? m.importanceScore.toFixed(2) : m.importanceScore),
        'embedded: ' + (m.embeddingModelVersion || 'pending') + ' (' + (m.embeddingDimension || 0) + 'd)'
      ];
      parts.forEach((text) => {
        const span = document.createElement('span');
        span.textContent = text;
        meta.appendChild(span);
      });
      const idSpan = document.createElement('code');
      idSpan.textContent = m.memoryId;
      idSpan.title = 'Click to select for operations';
      idSpan.addEventListener('click', () => {
        if ($('mem-id')) $('mem-id').value = m.memoryId;
        if ($('prune-memory-id')) $('prune-memory-id').value = m.memoryId;
        toast('Selected memory ' + m.memoryId, 'ok');
      });
      meta.appendChild(idSpan);
      item.appendChild(content);
      item.appendChild(meta);
      container.appendChild(item);
    });
  }

  async function listMemories() {
    try {
      const memories = await api('/api/v1/memories?limit=50');
      renderMemories(memories);
      return memories;
    } catch (err) {
      handleError(err, 'out-memories');
      throw err;
    }
  }
  attachClick('btn-list-memories', async () => {
    try { await listMemories(); toast('Loaded memories', 'ok'); } catch (e) { /* handled */ }
  });

  attachForm('form-memory-create', async (fd) => {
    try {
      const conversationId = uuid();
      const payload = {
        content: fd.get('content'),
        memoryType: fd.get('memoryType'),
        sourceConversationId: conversationId,
        sourceSessionId: conversationId
      };
      const created = await api('/api/v1/memories', { method: 'POST', body: JSON.stringify(payload) });
      setOut('out-memories', created);
      if ($('mem-id')) $('mem-id').value = created.memoryId;
      const form = $('form-memory-create');
      if (form) form.reset();
      toast('Memory created — embedding + indexing is async via Kafka', 'ok');
      await listMemories();
    } catch (err) {
      handleError(err, 'out-memories');
    }
  });

  function memoryIdValue() {
    const id = ($('mem-id') && $('mem-id').value.trim()) || '';
    if (!id) throw new Error('Enter a memory ID first');
    return id;
  }

  attachClick('btn-mem-get', async () => {
    try {
      const data = await api('/api/v1/memories/' + encodeURIComponent(memoryIdValue()));
      setOut('out-memories', data);
    } catch (err) { handleError(err, 'out-memories'); }
  });

  attachClick('btn-mem-update', async () => {
    try {
      const content = ($('mem-content') && $('mem-content').value.trim()) || '';
      if (!content) throw new Error('Enter new content first');
      const data = await api('/api/v1/memories/' + encodeURIComponent(memoryIdValue()), {
        method: 'PUT',
        body: JSON.stringify({ content: content })
      });
      setOut('out-memories', data);
      toast('Memory updated (new version created)', 'ok');
      await listMemories();
    } catch (err) { handleError(err, 'out-memories'); }
  });

  attachClick('btn-mem-versions', async () => {
    try {
      const data = await api('/api/v1/memories/' + encodeURIComponent(memoryIdValue()) + '/versions');
      setOut('out-memories', data);
    } catch (err) { handleError(err, 'out-memories'); }
  });

  attachClick('btn-mem-delete', async () => {
    try {
      await api('/api/v1/memories/' + encodeURIComponent(memoryIdValue()), { method: 'DELETE' });
      setOut('out-memories', { deleted: true, memoryId: memoryIdValue() });
      toast('Memory soft-deleted', 'ok');
      await listMemories();
    } catch (err) { handleError(err, 'out-memories'); }
  });

  // ---------- Retrieval ----------

  attachForm('form-retrieval', async (fd) => {
    try {
      const payload = {
        query: fd.get('query'),
        tokenBudget: Number(fd.get('tokenBudget')) || 2048
      };
      const data = await api('/api/v1/retrieval', { method: 'POST', body: JSON.stringify(payload) });
      setOut('out-retrieval', data);
      const container = $('retrieval-results');
      container.classList.remove('muted');
      container.innerHTML = '';
      if (!data.memories || !data.memories.length) {
        container.innerHTML = '<div class="muted">No matching memories found.</div>';
        return;
      }
      data.memories.forEach((m, idx) => {
        const item = document.createElement('div');
        item.className = 'item';
        const head = document.createElement('h4');
        head.textContent = '#' + (idx + 1) + ' · score ' + (typeof m.score === 'number' ? m.score.toFixed(4) : m.score) + ' · ' + m.memoryType;
        const body = document.createElement('div');
        body.textContent = m.content;
        const meta = document.createElement('div');
        meta.className = 'meta';
        meta.textContent = 'memoryId: ' + m.memoryId + ' · importance ' + m.importanceScore;
        item.appendChild(head);
        item.appendChild(body);
        item.appendChild(meta);
        container.appendChild(item);
      });
    } catch (err) {
      handleError(err, 'out-retrieval');
    }
  });

  // ---------- Agent ----------

  attachForm('form-agent', async (fd) => {
    try {
      const payload = { message: fd.get('message') };
      const cid = (fd.get('conversationId') || '').trim();
      if (cid) payload.conversationId = cid;
      const data = await api('/api/v1/agent/converse', { method: 'POST', body: JSON.stringify(payload) });
      setOut('out-agent', data);
      const el = $('agent-response');
      el.classList.remove('muted');
      el.textContent = data.response + '\n\n— memories used: ' + data.memoriesUsed + ' · conversation: ' + data.conversationId;
      if ($('form-agent') && $('form-agent').conversationId) {
        $('form-agent').conversationId.value = data.conversationId || cid || '';
      }
    } catch (err) {
      handleError(err, 'out-agent');
    }
  });

  // ---------- Admin: tenant & users ----------

  function renderUsers(users) {
    const container = $('users-list');
    if (!container) return;
    if (!users || !users.length) {
      container.innerHTML = '<div class="muted">No users found.</div>';
      return;
    }
    container.classList.remove('muted');
    container.innerHTML = '';
    users.forEach((u) => {
      const item = document.createElement('div');
      item.className = 'item';
      const title = document.createElement('h4');
      title.textContent = (u.displayName || u.email) + (u.active ? '' : ' (deactivated)');
      const body = document.createElement('div');
      body.textContent = u.email + ' · ' + (u.roles || []).join(', ');
      const meta = document.createElement('div');
      meta.className = 'meta';
      const code = document.createElement('code');
      code.textContent = u.userId;
      code.title = 'Click to manage this user';
      code.addEventListener('click', () => {
        if ($('admin-user-id')) $('admin-user-id').value = u.userId;
        if ($('admin-user-roles')) $('admin-user-roles').value = (u.roles || []).join(',');
      });
      meta.appendChild(code);
      item.appendChild(title);
      item.appendChild(body);
      item.appendChild(meta);
      container.appendChild(item);
    });
  }

  attachClick('btn-tenant-get', async () => {
    try {
      const data = await api('/auth/tenant');
      setOut('out-admin', data);
      const form = $('form-tenant-update');
      if (form && data.name) form.name.value = data.name;
    } catch (err) { handleError(err, 'out-admin'); }
  });

  attachForm('form-tenant-update', async (fd) => {
    try {
      const data = await api('/auth/tenant', { method: 'PUT', body: JSON.stringify({ name: fd.get('name') }) });
      if (state.tenant) state.tenant = data;
      persistSession();
      renderAuthState();
      setOut('out-admin', data);
      toast('Tenant renamed', 'ok');
    } catch (err) { handleError(err, 'out-admin'); }
  });

  attachClick('btn-users-list', async () => {
    try {
      const users = await api('/auth/users');
      renderUsers(users);
      setOut('out-admin', users);
    } catch (err) { handleError(err, 'out-admin'); }
  });

  attachForm('form-user-create', async (fd, form) => {
    try {
      const rolesSelect = form.querySelector('select[name="roles"]');
      const roles = rolesSelect ? Array.from(rolesSelect.selectedOptions).map((o) => o.value) : [];
      const payload = {
        email: fd.get('email'),
        password: fd.get('password'),
        displayName: fd.get('displayName') || null,
        roles: roles
      };
      const created = await api('/auth/users', { method: 'POST', body: JSON.stringify(payload) });
      setOut('out-admin', created);
      toast('User created', 'ok');
      form.reset();
      const users = await api('/auth/users');
      renderUsers(users);
    } catch (err) { handleError(err, 'out-admin'); }
  });

  attachClick('btn-user-update-roles', async () => {
    try {
      const userId = ($('admin-user-id') && $('admin-user-id').value.trim()) || '';
      if (!userId) throw new Error('Enter a user ID');
      const roles = (($('admin-user-roles') && $('admin-user-roles').value) || '')
        .split(',').map((r) => r.trim()).filter(Boolean);
      const data = await api('/auth/users/' + encodeURIComponent(userId) + '/roles', {
        method: 'PUT',
        body: JSON.stringify({ roles: roles })
      });
      setOut('out-admin', data);
      toast('Roles updated', 'ok');
      const users = await api('/auth/users');
      renderUsers(users);
    } catch (err) { handleError(err, 'out-admin'); }
  });

  attachClick('btn-user-deactivate', async () => {
    try {
      const userId = ($('admin-user-id') && $('admin-user-id').value.trim()) || '';
      if (!userId) throw new Error('Enter a user ID');
      await api('/auth/users/' + encodeURIComponent(userId), { method: 'DELETE' });
      setOut('out-admin', { deactivated: true, userId: userId });
      toast('User deactivated; refresh tokens revoked', 'ok');
      const users = await api('/auth/users');
      renderUsers(users);
    } catch (err) { handleError(err, 'out-admin'); }
  });

  // ---------- GDPR ----------

  function gdprUserId(inputId) {
    const raw = ($(inputId) && $(inputId).value.trim()) || '';
    if (raw) return raw;
    if (state.user && state.user.userId) return state.user.userId;
    throw new Error('Sign in or enter a user ID');
  }

  attachClick('btn-gdpr-export', async () => {
    try {
      const userId = gdprUserId('gdpr-export-user');
      const data = await api('/api/v1/gdpr/export/' + encodeURIComponent(userId));
      setOut('out-gdpr', data);
      const blob = new Blob([typeof data === 'string' ? data : JSON.stringify(data, null, 2)], { type: 'application/json' });
      const url = URL.createObjectURL(blob);
      const a = document.createElement('a');
      a.href = url;
      a.download = 'dams-export-' + userId + '.json';
      document.body.appendChild(a);
      a.click();
      a.remove();
      URL.revokeObjectURL(url);
      toast('Export downloaded', 'ok');
    } catch (err) { handleError(err, 'out-gdpr'); }
  });

  attachClick('btn-gdpr-erase', async () => {
    try {
      const userId = gdprUserId('gdpr-erase-user');
      const data = await api('/api/v1/gdpr/erasure', { method: 'POST', body: JSON.stringify({ userId: userId }) });
      setOut('out-gdpr', data);
      if ($('gdpr-request-id') && data.requestId) $('gdpr-request-id').value = data.requestId;
      toast('Erasure request accepted', 'ok');
    } catch (err) { handleError(err, 'out-gdpr'); }
  });

  attachClick('btn-gdpr-status', async () => {
    try {
      const requestId = ($('gdpr-request-id') && $('gdpr-request-id').value.trim()) || '';
      if (!requestId) throw new Error('Enter a request ID');
      const data = await api('/api/v1/gdpr/erasure/' + encodeURIComponent(requestId));
      setOut('out-gdpr', data);
    } catch (err) { handleError(err, 'out-gdpr'); }
  });

  // ---------- Embedding models ----------

  async function loadCurrentModel() {
    try {
      const data = await api('/api/v1/embedding-models/current');
      setOut('model-current', data);
      return data;
    } catch (err) {
      handleError(err, 'out-models');
    }
  }
  attachClick('btn-model-current', loadCurrentModel);

  attachForm('form-model-switch', async (fd) => {
    try {
      const payload = {
        modelName: fd.get('modelName'),
        modelVersion: fd.get('modelVersion'),
        dimension: Number(fd.get('dimension'))
      };
      const data = await api('/api/v1/embedding-models/switch', { method: 'POST', body: JSON.stringify(payload) });
      setOut('out-models', data);
      toast('Model switched; reindex.triggered published', 'ok');
      await loadCurrentModel();
    } catch (err) { handleError(err, 'out-models'); }
  });

  attachClick('btn-reindex-run', async () => {
    try {
      const data = await api('/api/v1/embedding-models/reindex', { method: 'POST' });
      setOut('out-models', data);
      toast('Reindex job finished: ' + data.memoriesReindexed + ' memories reindexed', 'ok');
    } catch (err) { handleError(err, 'out-models'); }
  });

  // ---------- Pruning ----------

  async function loadPruningStatus() {
    try {
      const data = await api('/api/v1/pruning/status');
      setOut('pruning-status', data);
      return data;
    } catch (err) {
      handleError(err, 'out-pruning');
    }
  }
  attachClick('btn-pruning-status', loadPruningStatus);

  attachClick('btn-pruning-run', async () => {
    try {
      const data = await api('/api/v1/pruning/run', { method: 'POST' });
      setOut('out-pruning', data);
      toast('Pruning run complete: ' + data.pruned + ' pruned', 'ok');
      await loadPruningStatus();
    } catch (err) { handleError(err, 'out-pruning'); }
  });

  attachClick('btn-hard-delete', async () => {
    try {
      const data = await api('/api/v1/pruning/hard-delete', { method: 'POST' });
      setOut('out-pruning', data);
      toast('Hard-delete run complete: ' + data.deleted + ' deleted', 'ok');
      await loadPruningStatus();
    } catch (err) { handleError(err, 'out-pruning'); }
  });

  attachClick('btn-soft-delete-one', async () => {
    try {
      const id = ($('prune-memory-id') && $('prune-memory-id').value.trim()) || '';
      if (!id) throw new Error('Enter a memory ID');
      const data = await api('/api/v1/pruning/memories/' + encodeURIComponent(id) + '/soft-delete', { method: 'POST' });
      setOut('out-pruning', data);
      toast('Memory soft-deleted via pruning engine', 'ok');
      await loadPruningStatus();
    } catch (err) { handleError(err, 'out-pruning'); }
  });

  attachForm('form-summarize', async (fd) => {
    try {
      const memoryIds = String(fd.get('memoryIds') || '')
        .split(/[\s,]+/).map((s) => s.trim()).filter(Boolean);
      const payload = {
        memoryIds: memoryIds,
        pruneSources: Boolean(fd.get('pruneSources'))
      };
      const cid = String(fd.get('conversationId') || '').trim();
      if (cid) payload.sourceConversationId = cid;
      const data = await api('/api/v1/pruning/summarize', { method: 'POST', body: JSON.stringify(payload) });
      setOut('out-pruning', data);
      toast('Semantic summary saved as memory ' + data.memoryId, 'ok');
      await loadPruningStatus();
    } catch (err) { handleError(err, 'out-pruning'); }
  });

  // ---------- Navigation & boot ----------

  $$('.nav-btn').forEach((btn) => btn.addEventListener('click', () => go(btn.dataset.tab)));
  $$('[data-goto]').forEach((btn) => btn.addEventListener('click', () => go(btn.dataset.goto)));

  async function boot() {
    loadSession();
    renderAuthState();
    if (!state.accessToken) return;
    try {
      await loadMe();
      await listMemories().catch(() => {});
    } catch (err) {
      clearSession();
    }
  }

  boot();
})();
