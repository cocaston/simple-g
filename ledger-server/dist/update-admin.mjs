const releasesPath = '/api/v1/admin/android-releases';
const find = selector => document.querySelector(selector);

export function showReleaseManagement({api, modal, escape}) {
  modal('版本管理', `
    <form id="release-upload" class="form-grid">
      <label class="form-field">签名安装包<input name="apk" type="file" accept=".apk" required></label>
      <label class="form-field">更新清单<input name="manifest" type="file" accept=".json" required></label>
      <button type="submit" class="btn primary">上传并登记</button>
    </form>
    <details>
      <summary>登记服务器上已有的文件</summary>
      <form id="release-import" class="form-grid">
        <label class="form-field">内部版本号<input name="version" type="number" min="1" max="2100000000" required></label>
        <button type="submit" class="btn secondary">登记版本</button>
      </form>
    </details>
    <p id="release-status" role="status"></p>
    <div class="table-scroll"><table><thead><tr><th>版本</th><th>发布范围</th><th>状态</th><th></th></tr></thead><tbody id="release-list"></tbody></table></div>
    <button id="release-next" class="text-btn" hidden>加载更多</button>`,
    '<button class="btn secondary" data-close>关闭</button>', true);

  const form = find('#release-import');
  const upload = find('#release-upload');
  const list = find('#release-list');
  const status = find('#release-status');
  const next = find('#release-next');
  const releases = new Map();
  let cursor;

  next.onclick = async () => {
    next.disabled = true;
    try {
      const data = await api(releasesPath + (cursor ? '?before=' + cursor : ''));
      for (const item of data.items) releases.set(item.versionCode,item);
      cursor = data.nextBefore;
      next.hidden = cursor === null;
      list.innerHTML = [...releases.values()].map(item => `<tr>
        <td>${escape(item.versionName)} · ${escape(item.versionCode)}</td>
        <td>${item.audience === 'all' ? '全部正式账号' : `${item.accountNumbers.length} 位指定用户`}</td>
        <td>${item.enabled ? '已发布' : '未发布或已暂停'}</td>
        <td><button class="text-btn" type="button" data-version="${escape(item.versionCode)}">配置发布</button></td>
      </tr>`).join('');
      if (!upload.querySelector('button').disabled) status.textContent = releases.size ? '' : '还没有登记版本';
    } catch (error) { status.textContent = error.message; }
    finally { next.disabled = false; }
  };
  upload.onsubmit = async event => {
    event.preventDefault();
    const button = upload.querySelector('button');
    const apk = upload.elements.apk.files[0];
    const manifest = upload.elements.manifest.files[0];
    if (!apk || !manifest || !apk.name.toLowerCase().endsWith('.apk') || !manifest.name.toLowerCase().endsWith('.json')) {
      status.textContent = '请选择 APK 安装包和 JSON 更新清单';
      return;
    }
    if (!apk.size || apk.size > 512*1024*1024 || !manifest.size || manifest.size > 32*1024) {
      status.textContent = 'APK 最大为 512 MiB，更新清单最大为 32 KiB';
      return;
    }
    button.disabled = true;
    status.textContent = '正在上传并校验…';
    try {
      let header;
      try { header = JSON.stringify(JSON.parse(await manifest.text())); }
      catch { throw Error('更新清单须为有效的 JSON 文件'); }
      const body = new Blob([header,'\n',apk],{type:'application/octet-stream'});
      const {release} = await api(releasesPath+'/upload',{method:'POST',body});
      if (upload.isConnected) editRelease({api,modal,escape},release,'上传完成，等待发布');
    } catch (error) { status.textContent = error.message; }
    finally { button.disabled = false; }
  };
  form.onsubmit = async event => {
    event.preventDefault();
    const button = form.querySelector('button');
    button.disabled = true;
    try {
      const {release} = await api(releasesPath,{method:'POST',body:{versionCode:form.elements.version.valueAsNumber}});
      if (form.isConnected) editRelease({api,modal,escape},release);
    } catch (error) { status.textContent = error.message; }
    finally { button.disabled = false; }
  };
  list.onclick = event => {
    const button = event.target.closest('[data-version]');
    if (button) editRelease({api,modal,escape},releases.get(Number(button.dataset.version)));
  };
  void next.onclick();
}

function editRelease(options, release, message = '') {
  const {api, modal, escape} = options;
  modal(`配置发布 · ${release.versionName}`, `
    <form id="release-edit" class="form-grid">
      <label class="form-field full">发布范围<select name="audience">
        <option value="selected">指定用户</option><option value="all">全部正式账号</option>
      </select></label>
      <div id="release-targets" class="full form-grid">
        <label class="form-field">按用户 ID 查询<input name="lookup" inputmode="numeric" maxlength="18"></label>
        <button id="release-find-account" class="btn secondary" type="button">查询</button>
        <div id="release-account-result" class="full" aria-live="polite"></div>
        <label class="form-field full">用户 ID（用换行或逗号分隔）<textarea name="numbers" rows="4" maxlength="10000">${escape(release.accountNumbers.join('\n'))}</textarea></label>
      </div>
      <label class="full"><input type="checkbox" name="enabled"${release.enabled?' checked':''}> 发布此版本</label>
      <p id="release-edit-status" class="full" role="status">${escape(message)}</p>
      <button class="btn primary" type="submit">保存发布设置</button>
    </form>`, '<button id="release-back" class="btn secondary" type="button">返回版本列表</button>');
  const form = find('#release-edit');
  const audience = form.elements.audience;
  audience.value = release.audience;
  const targets = find('#release-targets');
  const numbers = () => form.elements.numbers.value.split(/[\s,，、]+/).filter(Boolean);
  audience.onchange = () => { targets.hidden = audience.value === 'all'; };
  audience.onchange();
  const findButton = find('#release-find-account');
  const result = find('#release-account-result');
  form.elements.lookup.onkeydown = event => {
    if (event.key === 'Enter') { event.preventDefault(); findButton.click(); }
  };
  findButton.onclick = async () => {
    const number = form.elements.lookup.value.trim();
    result.textContent = '';
    if (!/^[1-9]\d{7,17}$/.test(number)) { result.textContent = '请输入有效的用户 ID'; return; }
    findButton.disabled = true;
    try {
      const {recipient:user} = await api(releasesPath+'/recipient',{method:'POST',body:{accountNumber:number}});
      if (!user) { result.textContent = '未找到此用户'; return; }
      const label = document.createElement('label');
      const included = document.createElement('input');
      included.type = 'checkbox';
      included.checked = numbers().includes(user.accountNumber);
      included.onchange = () => {
        const current = new Set(numbers());
        if (included.checked) current.add(user.accountNumber);
        else current.delete(user.accountNumber);
        form.elements.numbers.value = [...current].join('\n');
      };
      label.append(included, user.displayName ? ` ${user.displayName} · ${user.accountNumber}` : ` ${user.accountNumber}`);
      result.append(label);
    } catch (error) { result.textContent = error.message; }
    finally { findButton.disabled = false; }
  };
  form.elements.numbers.oninput = () => { result.textContent = ''; };
  find('#release-back').onclick = () => showReleaseManagement(options);
  form.onsubmit = async event => {
    event.preventDefault();
    const button = form.querySelector('button[type="submit"]');
    const status = form.querySelector('#release-edit-status');
    button.disabled = true;
    const enabled = form.elements.enabled.checked;
    try {
      await api(`${releasesPath}/${release.versionCode}`,{method:'PATCH',body:{
        enabled, audience:audience.value,
        accountNumbers:audience.value === 'selected' ? numbers() : [],
      }});
      status.textContent = enabled ? '发布设置已保存' : '已暂停分发';
    } catch (error) { status.textContent = error.message; }
    finally { button.disabled = false; }
  };
}
