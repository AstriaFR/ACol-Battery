// Runs once in the existing https://aco.local origin. No network or root bridge.
(async function exportV3(sink, storage, idb) {
  let total = 0, batch = [], size = 0;
  function flush() {
    if (!batch.length) return;
    const text = JSON.stringify(batch);
    for (let i = 0; i < text.length;) {
      let end = Math.min(text.length, i + 49152);
      // Never split a supplementary character across two WebView bridge calls.
      if (end < text.length && /[\uD800-\uDBFF]/.test(text[end - 1])) end--;
      if (!sink.part(text.slice(i, end), end === text.length)) throw Error('Import interrupted');
      i = end;
    }
    total += batch.length;
    batch = []; size = 0;
  }
  function emit(store, value) {
    batch.push([store, value]);
    size += JSON.stringify(value).length;
    if (size >= 49152 || batch.length >= 128) flush();
  }
  function open(name) {
    return new Promise((resolve, reject) => {
      const req = idb.open(name);
      let blocked = false;
      // Old WebViews without databases(): never create an absent database.
      let absent = false;
      req.onupgradeneeded = () => { absent = true; req.transaction.abort(); };
      req.onerror = () => absent ? resolve(null) : reject(req.error);
      req.onblocked = () => { blocked = true; reject(Error('Blocked: ' + name)); };
      req.onsuccess = () => blocked ? req.result.close() : resolve(req.result);
    });
  }
  function transfer(db, name, key) {
    return new Promise((resolve, reject) => {
      const tx = db.transaction(name, 'readonly');
      const store = tx.objectStore(name), count = store.count(), req = store.openCursor();
      let seen = 0;
      req.onsuccess = () => {
        try {
          const cur = req.result;
          if (!cur) return;
          emit(key, cur.value); seen++; cur.continue();
        } catch (error) { reject(error); tx.abort(); }
      };
      tx.onabort = () => reject(tx.error || Error(name));
      tx.oncomplete = () => seen === count.result ? resolve() : reject(Error('Count mismatch: ' + name));
    });
  }
  const dailyStores = ['summaries','hours','day_apps','hour_apps','app_hours','app_totals','progress','days'];
  const databases = ['daily-usage','charge-integral','screen-time','record-energy','interval-app'];
  async function cleanup(expected, keys) {
    // A previous launch may have committed SQLite but not finished deleting old stores.
    const marker = '__acol_v3_cleanup';
    const resume = storage.getItem(marker) === String(expected);
    let count = keys.length;
    const targets = [];
    for (const kind of databases) {
      const name = 'acol.' + kind + '.cache';
      const db = await open(name);
      if (!db) continue;
      try {
        const daily = kind === 'daily-usage';
        const allowed = daily ? dailyStores : ['records'];
        for (const store of Array.from(db.objectStoreNames)) {
          if (daily && (store === 'month_apps' || store === 'app_total_days')) continue;
          if (!allowed.includes(store)) throw Error('Unexpected store: ' + store);
          count += await new Promise((resolve, reject) => {
            const tx = db.transaction(store, 'readonly');
            const request = tx.objectStore(store).count();
            tx.oncomplete = () => resolve(request.result);
            tx.onabort = () => reject(tx.error || Error(store));
          });
        }
        targets.push(name);
      } finally { db.close(); }
    }
    if (count > expected || (!resume && count !== expected && count !== 0))
      throw Error('Legacy data changed after import');
    if (targets.length || keys.length) {
      storage.setItem(marker, String(expected));
      for (const name of targets) {
        await new Promise((resolve, reject) => {
          const req = idb.deleteDatabase(name);
          req.onblocked = () => reject(Error('Blocked: ' + name));
          req.onerror = () => reject(req.error);
          req.onsuccess = () => resolve();
        });
      }
      for (const key of keys) storage.removeItem(key);
    }
    storage.removeItem(marker);
    sink.finish(expected);
  }
  try {
    const keys = [];
    for (let i = 0; i < storage.length; i++) {
      const key = storage.key(i);
      if (/^(acol\.|battery_curves\.|battery_advanced\.)/.test(key)) keys.push(key);
    }
    if (typeof cleanupCount === 'number') {
      await cleanup(cleanupCount, keys);
      return;
    }
    for (const key of keys) emit('prefs', { key, value: storage.getItem(key) });
    let present = null;
    if (idb.databases) {
      try { present = new Set((await idb.databases()).map(x => x.name)); }
      catch { /* Older providers can still open the known names directly. */ }
    }
    for (const kind of databases) {
      const name = 'acol.' + kind + '.cache';
      if (present && !present.has(name)) continue;
      const db = await open(name);
      if (!db) continue;
      try {
        if (kind === 'daily-usage') {
          // month_apps and app_total_days are disposable materializations, rebuilt by indexed queries.
          for (const store of dailyStores) {
            if (db.objectStoreNames.contains(store)) await transfer(db, store, store);
          }
        } else await transfer(db, 'records', name);
      } finally { db.close(); }
    }
    flush(); sink.finish(total);
  } catch (error) { sink.fail(String(error)); }
})(FrontImport, localStorage, indexedDB);
