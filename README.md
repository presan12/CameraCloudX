# Camera Cloud X

Capture RAW (DNG) on your phone, develop and enhance it at full resolution on a free cloud server, and save the JPEG to your Gallery.

- `android-app/`: the Android app (Kotlin). Captures RAW with Camera2 or picks an existing DNG.
- `hf-space/`: the backend, built to run on a free Hugging Face Space (16 GB RAM, 2 vCPU).

## 1. Deploy the backend (Hugging Face Spaces)

1. Create a free account at huggingface.co.
2. New → Space. Name it `cameracloudx`, SDK = **Docker**, template **Blank**, hardware **CPU basic (free)**, visibility **Public**.
3. Open the Space → Files → **Add file → Upload files**. Upload everything inside `hf-space/` (the `README.md`, `Dockerfile`, `requirements.txt` and the `app` folder), then commit.
4. Wait for the build (about 3 to 5 minutes) until the status says **Running**.
5. Your address is `https://<your-username>-cameracloudx.hf.space`. Open `/health` on it and you should see `{"status":"ok",...}`.

Free Spaces sleep after a period of inactivity; the app wakes them automatically (allow a minute or two).

## 2. Build the app

Push this repo to GitHub. The **Android build** workflow produces an APK under Actions → latest run → Artifacts (`camera-cloud-x-debug`). Install it on your phone.

## 3. Use it

Open the app, paste your Space address into **Cloud server address**, then **Capture RAW photo** (or **Choose RAW photo**) → **Enhance in the cloud**. Results are saved to Pictures/CameraCloudX. Captured originals are kept in Downloads/CameraCloudX (Android 10+).

## Notes

- Some phones do not expose RAW capture to third-party apps. If yours does not, shoot DNG in your camera's Pro mode and use **Choose RAW photo**.
- Processing is classical (exposure, denoise, local contrast, sharpening). It does not invent detail.
- Do not commit private RAW photos to a public repository.
