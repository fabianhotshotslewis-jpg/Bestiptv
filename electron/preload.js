const { contextBridge, ipcRenderer } = require('electron');
contextBridge.exposeInMainWorld('desk', {
  startRecording: (url, file) => ipcRenderer.invoke('rec-start', { url, file }),
  stopRecording: () => ipcRenderer.invoke('rec-stop'),
  isPortable: !!process.env.PORTABLE_EXECUTABLE_DIR,
  installUpdate: (url, name) => ipcRenderer.invoke('update-install', { url, name }),
  onUpdateProgress: cb => ipcRenderer.on('update-progress', (e, p) => cb(p)),
  keepAwake: on => ipcRenderer.invoke('keep-awake', on),
  popOut: on => ipcRenderer.invoke('pop-out', on),
  openRecordings: () => ipcRenderer.invoke('rec-open'),
  onRecordingEnded: cb => ipcRenderer.on('rec-ended', (e, info) => cb(info))
});
