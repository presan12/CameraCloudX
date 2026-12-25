from __future__ import annotations

import os
import tempfile
import threading
import time
import uuid
from concurrent.futures import ThreadPoolExecutor
from dataclasses import dataclass, field

from fastapi import FastAPI, File, HTTPException, UploadFile
from fastapi.responses import JSONResponse, Response

from .processor import enhance_dng_path

VERSION = "0.3.0"
MAX_UPLOAD_BYTES = 200 * 1024 * 1024
JOB_TTL_SECONDS = 30 * 60

app = FastAPI(title="Camera Cloud X API", version=VERSION)

# One job at a time keeps memory predictable; others wait in the queue.
_pool = ThreadPoolExecutor(max_workers=1)
_jobs: dict[str, "Job"] = {}
_lock = threading.Lock()


@dataclass
class Job:
    id: str
    state: str = "queued"  # queued | processing | done | error
    error: str = ""
    result: bytes = b""
    created: float = field(default_factory=time.time)


def _cleanup() -> None:
    cutoff = time.time() - JOB_TTL_SECONDS
    with _lock:
        for jid in [j for j, job in _jobs.items() if job.created < cutoff]:
            del _jobs[jid]


def _run(job: Job, path: str, half_size: bool) -> None:
    job.state = "processing"
    try:
        job.result = enhance_dng_path(path, half_size=half_size)
        job.state = "done"
    except Exception:  # noqa: BLE001 - never leak decoder internals to clients
        job.error = "Could not decode this DNG. Confirm it is a genuine supported RAW file."
        job.state = "error"
    finally:
        try:
            os.unlink(path)
        except OSError:
            pass


@app.get("/")
def root():
    return {"service": "camera-cloud-x", "status": "ok", "version": VERSION}


@app.get("/health")
def health():
    return {"status": "ok", "service": "camera-cloud-x", "version": VERSION}


@app.post("/v1/jobs")
async def create_job(file: UploadFile = File(...), half_size: bool = False):
    """Upload a DNG; returns a job id immediately. Poll /v1/jobs/{id}."""
    _cleanup()
    if not (file.filename or "").lower().endswith(".dng"):
        raise HTTPException(status_code=415, detail="Only .dng files are accepted.")

    size = 0
    tmp = tempfile.NamedTemporaryFile(suffix=".dng", delete=False)
    try:
        with tmp:
            while chunk := await file.read(1024 * 1024):
                size += len(chunk)
                if size > MAX_UPLOAD_BYTES:
                    raise HTTPException(status_code=413, detail="File is too large.")
                tmp.write(chunk)
        if size == 0:
            raise HTTPException(status_code=400, detail="Uploaded file is empty.")
    except BaseException:
        try:
            os.unlink(tmp.name)
        except OSError:
            pass
        raise

    job = Job(id=uuid.uuid4().hex)
    with _lock:
        _jobs[job.id] = job
    _pool.submit(_run, job, tmp.name, half_size)
    return {"job_id": job.id, "state": job.state}


@app.get("/v1/jobs/{job_id}")
def job_status(job_id: str):
    job = _jobs.get(job_id)
    if job is None:
        raise HTTPException(status_code=404, detail="Unknown or expired job.")
    return {"job_id": job.id, "state": job.state, "error": job.error}


@app.get("/v1/jobs/{job_id}/result")
def job_result(job_id: str):
    job = _jobs.get(job_id)
    if job is None:
        raise HTTPException(status_code=404, detail="Unknown or expired job.")
    if job.state == "error":
        return JSONResponse(status_code=422, content={"detail": job.error})
    if job.state != "done":
        raise HTTPException(status_code=409, detail="Job is not finished yet.")
    return Response(
        content=job.result,
        media_type="image/jpeg",
        headers={"Content-Disposition": 'attachment; filename="camera-cloud-x.jpg"'},
    )
