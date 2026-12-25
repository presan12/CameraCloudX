# Roadmap

## v0.1 — First prototype
- [x] FastAPI DNG upload endpoint
- [x] RAW development via rawpy / LibRaw
- [x] Conservative denoise, local contrast and sharpening
- [x] Minimal Android DNG picker and upload client
- [ ] Test with genuine Vivo Y400 DNG samples
- [ ] Verify output against stock JPEG and unprocessed DNG render

## v0.2 — Better image pipeline
- [ ] Inspect camera metadata and black/white levels
- [ ] Tune denoising strength by ISO and image noise
- [ ] Add exposure, highlight and shadow controls
- [ ] Add before/after preview and processing settings
- [ ] Preserve EXIF metadata where practical

## v0.3 — Cloud service hardening
- [ ] HTTPS and authentication
- [ ] Upload quotas and request timeouts
- [ ] Object-free processing / explicit retention policy
- [ ] Job progress and cancellation
- [ ] Deployable GPU worker interface

## v0.4 — Computational photography
- [ ] Optional multi-frame RAW stacking when capture inputs permit
- [ ] Scene-aware colour profiles
- [ ] Model-based denoising, evaluated against classical methods
- [ ] Optional TIFF/DNG export only if a valid RAW-preserving workflow is implemented
