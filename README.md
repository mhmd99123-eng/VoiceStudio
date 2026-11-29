# VoiceStudio AI
Android ARM64 offline neural voice studio. v0.1.0 experimental.

## Build
GitHub Actions builds an installable debug-signed APK and publishes it to apk-latest.
On device, select a voice, download its model once, then generate and export WAV without Internet.
No accounts, analytics, cloud inference, or uploading text/audio.

## Models
Initial runtime: Sherpa-ONNX 1.12.20, Piper VITS Arabic SA-labelled voices Miro and Dii. These are evaluation voices, not independently verified native Najdi voices. Their original model licenses restrict commercial use; do not use output commercially without confirming rights. We download models from the upstream host rather than bundling them. See https://huggingface.co/Phoonnx/phoonnx_ar_miro_espeak and https://k2-fsa.github.io/sherpa/onnx/tts/all/Arabic/vits-piper-ar_JO-SA_miro-high.html.
Quality target: native Saudi narration. Tiny Voca Saudi (Apache-2.0) and Nabra Saudi 82M need their specific phonetic frontends/export, not generic VITS loading; not integrated yet.
## Privacy
WAV files are saved in the app cache until exported through Android's document picker. Internet permission is used for model downloads only. Debug APK signing keys may differ between CI runners; use your own protected release key for seamless updates.
