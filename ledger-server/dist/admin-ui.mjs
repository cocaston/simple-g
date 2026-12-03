export function showUserManagement({api, modal, escape}) {
  modal('用户管理', `
    <form id="admin-create-user" class="form-grid">
      <label class="form-field">用户名<input name="username" autocomplete="off" autocapitalize="none" required minlength="3" maxlength="40"></label>
      <label class="form-field">初始密码<input type="password" autocomplete="new-password" required minlength="12" maxlength="128"></label>
      <button type="submit" class="btn primary">创建普通账号</button>
    </form>
    <p id="admin-status" role="status"></p>
    <div class="table-scroll"><table><thead><tr><th>用户名</th><th>用户 ID</th><th>角色</th><th>状态</th><th>操作</th></tr></thead><tbody id="admin-users"></tbody></table></div>
    <button id="admin-next-page" class="text-btn" hidden>加载更多</button>`,
    '<button class="btn secondary" data-close>关闭</button>', true);

  const form = document.querySelector('#admin-create-user');
  const list = document.querySelector('#admin-users');
  const status = document.querySelector('#admin-status');
  const next = document.querySelector('#admin-next-page');
  const users = new Map();
  let cursor = null;

  function render() {
    list.innerHTML = [...users.values()].map(user => `
      <tr><td>${escape(user.username)}</td><td>${escape(user.accountNumber)}</td><td>${user.role==='admin'?'管理员':'普通用户'}</td>
      <td>${user.disabled?'已停用':'启用'}</td>
      <td>${user.role==='user'?'<button type="button" class="text-btn" data-account="'+escape(user.id)+'">'+(user.disabled?'恢复账号':'停用账号')+'</button>':'—'}</td></tr>`).join('');
    next.hidden = !cursor;
  }

  async function loadPage() {
    next.disabled = true;
    const path = '/api/v1/admin/users'+(cursor?'?after='+encodeURIComponent(cursor):'');
    try {
      const data = await api(path);
      for (const user of data.items) users.set(user.id, user);
      cursor = data.nextAfter;
      render();
    } catch (error) {
      status.textContent = error.message;
    } finally {
      next.disabled = false;
    }
  }
  next.onclick = loadPage;
  form.onsubmit = async event => {
    event.preventDefault();
    const submit = form.querySelector('button[type="submit"]');
    const password = form.querySelector('input[type="password"]');
    submit.disabled = true;
    status.textContent = '';
    try {
      const {user} = await api('/api/v1/admin/users', {
        method: 'POST', body: {username: form.elements.username.value, password: password.value},
      });
      form.reset();
      users.set(user.id, user);
      render();
      status.textContent = '已创建 '+user.username;
    } catch (error) {
      status.textContent = error.message;
    } finally {
      password.value = '';
      submit.disabled = false;
    }
  };
  list.onclick = async event => {
    const button = event.target.closest('[data-account]');
    const user = button && users.get(button.dataset.account);
    if (!user || button.disabled) return;
    if (!user.disabled && !confirm('停用 '+user.username+' 并撤销该账号的所有登录会话？')) return;
    button.disabled = true;
    try {
      const result = await api('/api/v1/admin/users/'+encodeURIComponent(user.id), {
        method: 'PATCH', body: {disabled: !user.disabled},
      });
      users.set(user.id, result.user);
      render();
      status.textContent = result.user.disabled?'账号已停用，登录会话已撤销':'账号已恢复';
    } catch (error) {
      status.textContent = error.message;
    } finally {
      button.disabled = false;
    }
  };
  void loadPage();
}
