import {problem} from './ledger.mjs';

const maxAudioBytes = 44 + 16000 * 2 * 60;

async function readWav(req) {
  if (req.headers['content-type']?.toLowerCase() !== 'audio/wav' || req.headers['content-encoding']) {
    throw problem('WAV_REQUIRED', '请上传 WAV 录音', 415);
  }
  if (Number(req.headers['content-length']) > maxAudioBytes) {
    throw problem('PAYLOAD_TOO_LARGE', '单次录音最多 60 秒', 413);
  }
  let size = 0;
  const chunks = [];
  // Leave the connection open so the API can return a JSON error when the limit is exceeded.
  for await (const chunk of req.iterator({destroyOnReturn:false})) {
    size += chunk.length;
    if (size > maxAudioBytes) throw problem('PAYLOAD_TOO_LARGE', '单次录音最多 60 秒', 413);
    chunks.push(chunk);
  }
  const wav = Buffer.concat(chunks, size);
  if (size <= 44 || size % 2 || wav.toString('latin1', 0, 4) !== 'RIFF' || wav.readUInt32LE(4) !== size - 8 ||
      wav.toString('latin1', 8, 16) !== 'WAVEfmt ' || wav.readUInt32LE(16) !== 16 || wav.readUInt16LE(20) !== 1 ||
      wav.readUInt16LE(22) !== 1 || wav.readUInt32LE(24) !== 16000 || wav.readUInt32LE(28) !== 32000 ||
      wav.readUInt16LE(32) !== 2 || wav.readUInt16LE(34) !== 16 || wav.toString('latin1', 36, 40) !== 'data' ||
      wav.readUInt32LE(40) !== size - 44) {
    throw problem('INVALID_WAV', '录音须为 16 kHz、单声道、16 位 PCM WAV');
  }
  return wav;
}

export function speechTranscriber({apiKey, request = fetch}, auth) {
  let active = 0;
  return async (req, res, session) => {
    if (!apiKey) throw problem('SPEECH_DISABLED', '在线语音识别未配置', 503);
    if (active >= 4) throw problem('SPEECH_BUSY', '在线语音识别繁忙，请稍后重试', 429);
    active++;
    const controller = new AbortController();
    const abort = () => controller.abort();
    res.once('close', abort);
    try {
      const wav = await readWav(req);
      auth.assertSession(session);
      if (res.destroyed) return;
      auth.limitSpeech(session);
      const form = new FormData();
      form.append('file', new Blob([wav], {type:'audio/wav'}), 'speech.wav');
      try {
        const response = await request('https://api.deepseek.com/v1/tools/asr', {
          method:'POST',
          headers:{Authorization:`Bearer ${apiKey}`},
          body:form,
          redirect:'error',
          signal:AbortSignal.any([controller.signal, AbortSignal.timeout(8000)]),
        });
        if (!response.ok) {
          await response.body?.cancel();
          throw Error('ASR request failed');
        }
        const {text} = await response.json();
        if (typeof text !== 'string') throw Error('Invalid ASR response');
        return {text:text.trim().slice(0,500)};
      } catch {
        throw problem('SPEECH_UNAVAILABLE', '在线语音识别暂不可用', 502);
      }
    } finally {
      res.off('close', abort);
      active--;
    }
  };
}
