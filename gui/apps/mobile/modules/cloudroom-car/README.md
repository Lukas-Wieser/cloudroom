# Cloudroom in Android Auto

Steer your agents from the car: projects and threads as a messaging app, spoken replies, new threads, and calls with an
agent. Texts are in English and German.

## Building

Run `android/fetch-sherpa.sh` once: it downloads the speech engine ([sherpa-onnx](https://github.com/k2-fsa/sherpa-onnx),
Apache 2.0), which is too large for git. Then build the app as usual with `scripts/android-build.sh`.

## Speech models

Both are optional, and the phone downloads them only when they are switched on in the car settings:

- Whisper small, for understanding speech (about 375 MB)
- [Supertonic 3](https://huggingface.co/Supertone/supertonic-3), for reading aloud (about 145 MB, OpenRAIL-M license)

## Trying it on a computer

Start the head unit server in Android Auto's developer settings, run `adb forward tcp:5277 tcp:5277`, then Google's
`desktop-head-unit`.

In a real car, Android Auto shows the messaging screens only for apps installed from Google Play. Other builds appear as
a media app and in message notifications.
