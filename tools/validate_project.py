#!/usr/bin/env python3
"""Static integration checks only; this does not execute Android MediaCodec/TTS."""
from pathlib import Path
import json, sys
root = Path(__file__).resolve().parents[1]
checks = []
def check(name, ok, detail):
    checks.append((name, bool(ok), detail))

app = (root/'app.js').read_text()
worker = (root/'android/app/src/main/java/org/historiavideototal/VideoRenderWorker.kt').read_text()
audio = (root/'android/app/src/main/java/org/historiavideototal/AudioPipeline.kt').read_text()
main = (root/'android/app/src/main/java/org/historiavideototal/MainActivity.kt').read_text()
timeline = (root/'android/app/src/main/java/org/historiavideototal/EpisodeTimeline.kt').read_text()
manifest = (root/'android/app/src/main/AndroidManifest.xml').read_text()
workflow = (root/'.github/workflows/android-apk.yml').read_text()
cloud_doc = (root/'ANDROID-CLOUD-BUILD.md').read_text()
story_parser = (root/'story-parser.js').read_text()
asset_app = (root/'android/app/src/main/assets/www/app.js').read_text()
asset_parser = (root/'android/app/src/main/assets/www/story-parser.js').read_text()
service_worker = (root/'sw.js').read_text()
fixture = json.loads((root/'test-fixtures/audio-two-scene-episode.json').read_text())

check('Interface chama ponte Android', 'AndroidVideo.startEpisode' in app and 'getStatus(workId)' in app, 'start/status bridge')
check('H.264 e MediaMuxer no worker', 'MIMETYPE_VIDEO_AVC' in worker and 'MediaMuxer' in worker, 'native video encoding')
check('TTS local e AAC no pipeline', 'TextToSpeech' in audio and 'MIME_AAC' in audio and 'MediaCodec' in audio, 'speech + AAC encoder')
check('Vozes TTS sem rede', 'isNetworkConnectionRequired' in audio and 'isNetworkConnectionRequired' in main, 'only locally available Portuguese voices are offered and selected')
check('Mux de áudio e vídeo', 'muxAudioVideo' in audio and 'copySamplesInterleaved' in audio and 'muxerInstance.addTrack(format)' in audio, 'two-track mux with presentation-time interleaving')
check('Validação estrita de faixas finais', 'MediaExtractor' in worker and 'MediaFormat.MIMETYPE_VIDEO_AVC' in worker and 'audio/mp4a-latm' in worker and 'differenceMs > 1000L' in worker, 'exact H.264/AAC MIME, readable samples and duration tolerance')
check('Timeline compartilhada', 'EpisodeTimeline.build' in worker and 'EpisodeTimeline.build' in audio, 'common scene timing')
check('Áudio consome segmentos ordenados', 'optJSONArray("segments")' in audio and 'segment.optLong("startMs"' in audio, 'ordered parser segments reach TTS scheduling')
check('Pré-valida memória antes do vídeo', 'validateMemoryBudget(episodeDurationMs)' in worker and 'fun validateMemoryBudget' in audio, 'oversized PCM timelines fail before wasting video render time')
check('PTS do AAC alinhado ao primeiro frame', 'presentationOffsetUs' in audio and 'firstTrackSampleTimeUs(videoFile' in worker, 'audio track begins at the video track timestamp origin')
check('Legendas consomem segmentos ordenados', 'optJSONArray("segments")' in worker and 'segment.optLong("startMs"' in worker, 'captions follow the same scene timeline as audio')
check('Payload grande fora do WorkManager Data', 'KEY_PAYLOAD_FILE' in main and 'FileOutputStream' in main and 'getString(KEY_PAYLOAD_FILE)' in worker, 'JSON is persisted privately and only a small path is passed to WorkManager')
check('Ponte WebView restrita à página local', 'allowUniversalAccessFromFileURLs = false' in main and 'allowFileAccessFromFileURLs = false' in main and 'shouldOverrideUrlLoading' in main, 'external navigation is blocked and file-origin cross-access is disabled')
check('Arquivos web sincronizados com APK', app == asset_app and story_parser == asset_parser, 'root web files and bundled Android assets are byte-identical')
check('Service worker inclui parser offline', './story-parser.js' in service_worker and "request.mode === 'navigate'" in service_worker, 'parser is cached and failed subresources do not receive HTML fallback')
check('Projetos locais não se sobrescrevem', 'createProjectId()' in app and 'projectPicker' in app and 'projectPicker' in (root/'index.html').read_text(), 'new/imported projects receive distinct IDs and can be reopened')
check('Recuperação por etapas validadas', 'episode-work/$id' in worker and 'video-complete' in worker and 'audio-complete' in worker and 'containsTrack' in worker, 'reuses completed video/audio stages after worker process restart; not per-scene resume')
check('Checkpoint exige amostra legível', 'extractor.readSampleData(sample, 0) > 0' in worker, 'corrupt or empty media stages are not reused')
check('Parser automático de roteiro', 'HVTStoryParser.parse' in app and 'dialogues.push' in story_parser and 'narration' in story_parser, 'speaker-colon lines become dialogue; remaining lines become narration')
check('Movimento procedural multi-personagem', 'drawAnimatedCharacter' in worker and 'drawLine' in worker and 'characters.length().coerceAtMost(3)' in worker, 'simple procedural body motion for up to three cast members')
check('Exportação MediaStore', 'MediaStore.Video.Media' in worker and 'publishToGallery' in worker, 'gallery export')
check('História teste tem duas cenas e dois personagens', len(fixture.get('scenes', [])) >= 2 and len(fixture.get('characters', [])) >= 2, 'fixture structure')
check('Fixture cobre segmentos intercalados', all(isinstance(scene.get('segments'), list) and len(scene['segments']) > 0 for scene in fixture.get('scenes', [])), 'episode fixture exercises ordered narration/dialogue segments')
check('Barra de progresso usa frames totais', 'progressFraction' in worker and 'frameIndex + 1' in worker, 'visual progress is based on the full encoded timeline')
check('Shaders reutilizados entre frames', 'val backgrounds: Array<android.graphics.Shader>' in worker and 'backgrounds[sceneIndex % backgrounds.size]' in worker, 'gradient objects are created once per render, not every frame')
check('Divisão de fala respeita limite do TTS', 'TextToSpeech.getMaxSpeechInputLength()' in audio and 'EpisodeTimeline.splitSpeechText' in audio, 'long dialogue/narration is split before synthesizeToFile')
check('Parser e timeline concordam em falas longas', 'splitSpeechText' in story_parser and 'chunks * 900' in story_parser and 'chunks * 900L' in timeline, 'estimated timing includes each TTS chunk')
check('WAV valida limites RIFF', 'chunkEnd > bytes.size' in audio and 'channels !in 1..8' in audio, 'malformed or oversized WAV chunks are rejected')
check('MP4 só aparece na galeria após cópia', 'MediaStore.Video.Media.IS_PENDING' in worker and 'put(MediaStore.Video.Media.IS_PENDING, 0)' in worker, 'MediaStore pending flag protects partial exports')
check('Surface do encoder é liberada', 'inputSurface?.release()' in worker, 'native rendering releases the input Surface')
check('Surface do encoder usa Canvas acelerado', 'surface.lockHardwareCanvas()' in worker, 'MediaCodec input surface uses hardware-accelerated drawing')
check('Renderizador WebM libera captura em erro', 'renderFailed' in app and 'stream.getTracks().forEach(track=>track.stop())' in app, 'browser capture tracks are stopped on failures')
check('APK não solicita internet', 'android.permission.INTERNET' not in manifest and 'android:allowBackup="false"' in manifest, 'offline app does not request network or automatic app-data backup')
check('Permissão de serviço foreground', 'FOREGROUND_SERVICE' in manifest, 'foreground render service')
check('Compatibilidade de gravação Android 8/9', 'WRITE_EXTERNAL_STORAGE' in manifest and 'maxSdkVersion="28"' in manifest and 'requestPermissions' in main, 'legacy storage permission is limited to API 28 and requested when needed')
check('Workflow de compilação na nuvem', "gradle-version: '8.11.1'" in workflow and 'assembleDebug' in workflow and 'upload-artifact@v4' in workflow, 'provisions Gradle and publishes APK artifact')
check('Provisionamento Android SDK', 'platforms;android-35' in workflow and 'build-tools;35.0.0' in workflow, 'installs pinned Android SDK packages')
check('Documentação para compilar sem PC', 'GitHub Actions' in cloud_doc and 'Run workflow' in cloud_doc, 'phone-friendly cloud build instructions')

failed = 0
for name, ok, detail in checks:
    print(('PASS' if ok else 'FAIL') + ' | ' + name + ' | ' + detail)
    failed += not ok
print(f'\n{len(checks)-failed}/{len(checks)} verificações estáticas passaram.')
print('ATENÇÃO: nenhuma destas verificações compila ou executa MediaCodec, MediaMuxer ou TextToSpeech no Android.')
sys.exit(1 if failed else 0)
