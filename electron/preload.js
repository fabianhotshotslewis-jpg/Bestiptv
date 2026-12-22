const { contextBridge, ipcRenderer } = require('electron');
contextBridge.exposeInMainWorld('desk', {
  startRecording: (url, file) => ipcRenderer.invoke('rec-start', { url, file }),
  stopRecording: () => ipcRenderer.invoke('rec-stop'),
  rewindStart: (url, minutes) => ipcRenderer.invoke('rewind-start', { url, minutes }),
  rewindStop: () => ipcRenderer.invoke('rewind-stop'),
  isPortable: !!process.env.PORTABLE_EXECUTABLE_DIR,
  installUpdate: (url, name) => ipcRenderer.invoke('update-install', { url, name }),
  onUpdateProgress: cb => ipcRenderer.on('update-progress', (e, p) => cb(p)),
  getText: url => ipcRenderer.invoke('get-text', url),
  keepAwake: on => ipcRenderer.invoke('keep-awake', on),
  popOut: on => ipcRenderer.invoke('pop-out', on),
  openRecordings: () => ipcRenderer.invoke('rec-open'),
  onRecordingEnded: cb => ipcRenderer.on('rec-ended', (e, info) => cb(info))
});
