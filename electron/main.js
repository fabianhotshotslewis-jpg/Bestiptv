// IslandView desktop shell (Windows). Loads the shared app and handles recording.
const { app, BrowserWindow, ipcMain, shell, Menu } = require('electron');
const path = require('path'), fs = require('fs'), http = require('http'), https = require('https');
const rewind = require('./rewind');

let win, rec = null;
const recDir = () => path.join(app.getPath('videos'), 'IslandView');

function createWindow(){
  Menu.setApplicationMenu(null);
  win = new BrowserWindow({
    width: 1280, height: 760, minWidth: 900, minHeight: 560, backgroundColor: '#0d1117',
    icon: path.join(__dirname, '..', 'build', 'icon.png'), title: 'IslandView',
    webPreferences: {
      preload: path.join(__dirname, 'preload.js'),
      contextIsolation: true,
      // IPTV servers don't send browser permission headers; this lets the app talk to them directly
      webSecurity: false,
      autoplayPolicy: 'no-user-gesture-required'
    }
  });
  win.loadFile(path.join(__dirname, '..', 'www', 'index.html'));
  win.webContents.on('before-input-event', (e, input) => {
    if(input.type === 'keyDown' && input.key === 'F11') win.setFullScreen(!win.isFullScreen());
  });
}

function stopRec(error){
  if(!rec) return;
  const r = rec; rec = null;
  try{ r.req.destroy(); }catch(e){}
  try{ r.file.end(); }catch(e){}
  if(error && win && !win.isDestroyed()) win.webContents.send('rec-ended', { error });
}

function fetchStream(url, hops, cb){
  const mod = url.startsWith('https') ? https : http;
  const req = mod.get(url, { headers: { 'User-Agent': 'IslandView/1.0' } }, res => {
    if(res.statusCode >= 300 && res.statusCode < 400 && res.headers.location && hops < 5){
      res.resume(); return fetchStream(new URL(res.headers.location, url).toString(), hops + 1, cb);
    }
    cb(null, res, req);
  });
  req.on('error', err => cb(err));
  return req;
}

ipcMain.handle('rec-start', async (e, { url, file }) => {
  stopRec();
  fs.mkdirSync(recDir(), { recursive: true });
  const target = path.join(recDir(), file);
  return new Promise(resolve => {
    fetchStream(url, 0, (err, res, req) => {
      if(err) return resolve({ ok: false, error: err.message });
      if(res.statusCode !== 200){ res.resume(); return resolve({ ok: false, error: 'Server replied ' + res.statusCode }); }
      const out = fs.createWriteStream(target);
      rec = { req, file: out, target };
      res.pipe(out);
      res.on('end', () => stopRec('the channel stopped sending'));
      res.on('error', er => stopRec(er.message));
      resolve({ ok: true, path: target });
    });
  });
});
ipcMain.handle('rec-stop', async () => { stopRec(); return { ok: true }; });
// Rewind live TV: keep the last few minutes in a temp folder and play them from there
ipcMain.handle('rewind-start', async (e, { url, minutes }) => rewind.startRewind(url, path.join(app.getPath('temp'), 'IslandView-rewind'), minutes));
ipcMain.handle('rewind-stop', async () => { rewind.stopRewind(); return { ok: true }; });
app.on('will-quit', () => rewind.stopRewind());
// Pop out: shrink to a small always-on-top video window in the corner, and back
let normalBounds = null;
ipcMain.handle('pop-out', async (e, on) => {
  if(!win) return;
  const { screen } = require('electron');
  if(on){
    if(win.isFullScreen()) win.setFullScreen(false);
    normalBounds = win.getBounds();
    const wa = screen.getDisplayMatching(normalBounds).workArea, w = 480, h = 270;
    win.setMinimumSize(320, 180);
    win.setAlwaysOnTop(true, 'floating');
    win.setBounds({ x: wa.x + wa.width - w - 16, y: wa.y + wa.height - h - 16, width: w, height: h });
  } else {
    win.setAlwaysOnTop(false);
    win.setMinimumSize(900, 560);
    if(normalBounds) win.setBounds(normalBounds);
  }
});
// Updates: download the new version, start it, and close this one
ipcMain.handle('update-install', async (e, { url, name }) => {
  const portable = process.env.PORTABLE_EXECUTABLE_DIR;
  if(!portable){
    // Installed copy: standard updater. Downloads in the background, installs silently, reopens IslandView.
    const { autoUpdater } = require('electron-updater');
    autoUpdater.autoDownload = false;
    autoUpdater.removeAllListeners('download-progress');
    autoUpdater.on('download-progress', p => win.webContents.send('update-progress', Math.floor(p.percent)));
    const r = await autoUpdater.checkForUpdates();
    if(!r || !r.updateInfo) throw new Error('No update found');
    await autoUpdater.downloadUpdate();
    win.webContents.send('update-progress', 100);
    setTimeout(() => autoUpdater.quitAndInstall(true, true), 600);   // silent install, then start the new version
    return { ok: true };
  }
  const target = path.join(portable || app.getPath('temp'), name);
  await new Promise((resolve, reject) => {
    fetchStream(url, 0, (err, res) => {
      if(err) return reject(err);
      if(res.statusCode !== 200){ res.resume(); return reject(new Error('Download failed (' + res.statusCode + ')')); }
      const total = +res.headers['content-length'] || 0; let done = 0, last = -1;
      const out = fs.createWriteStream(target);
      res.on('data', c => { done += c.length; const p = total ? Math.floor(done * 100 / total) : 0; if(p !== last && p % 5 === 0){ last = p; win.webContents.send('update-progress', p); } });
      res.pipe(out); out.on('finish', resolve); out.on('error', reject); res.on('error', reject);
    });
  });
  require('child_process').spawn(target, [], { detached: true, stdio: 'ignore' }).unref();
  setTimeout(() => app.quit(), 800);
  return { ok: true };
});
// Don't let the display sleep while something is playing
const { powerSaveBlocker } = require('electron');
let awakeId = null;
ipcMain.handle('get-text', async (e, url) => {   // update check without browser limits
  const { net } = require('electron');
  const r = await net.fetch(url, { headers: { 'User-Agent': 'IslandView' } });
  if (!r.ok) throw new Error('Server replied ' + r.status);
  return await r.text();
});
ipcMain.handle('keep-awake', async (e, on) => {
  if(on && awakeId === null) awakeId = powerSaveBlocker.start('prevent-display-sleep');
  if(!on && awakeId !== null){ powerSaveBlocker.stop(awakeId); awakeId = null; }
});
ipcMain.handle('rec-open', async () => { fs.mkdirSync(recDir(), { recursive: true }); shell.openPath(recDir()); });

app.whenReady().then(createWindow);
app.on('window-all-closed', () => { stopRec(); app.quit(); });
