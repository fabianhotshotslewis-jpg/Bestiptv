const { contextBridge, ipcRenderer } = require('electron');
contextBridge.exposeInMainWorld('desk', {
  startRecording: (url, file) => ipcRenderer.invoke('rec-start', { url, file }),
  stopRecording: () => ipcRenderer.invoke('rec-stop'),
  popOut: on => ipcRenderer.invoke('pop-out', on),
  openRecordings: () => ipcRenderer.invoke('rec-open'),
  onRecordingEnded: cb => ipcRenderer.on('rec-ended', (e, info) => cb(info))
});
