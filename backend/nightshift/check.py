"""Opt-in access check using one synthetic incident. Does not dial a number."""

import asyncio
import os
from pathlib import Path

import httpx
from dotenv import load_dotenv

from .sarvam import Sarvam


async def main():
    load_dotenv(Path(__file__).resolve().parents[2] / ".env")
    key = os.getenv("SARVAM_API_KEY")
    if not key:
        raise SystemExit("SARVAM_API_KEY missing. No requests made.")
    client = Sarvam(key)
    failed = []

    async def probe(name, operation):
        try:
            result = await operation
            if not result:
                raise ValueError("Empty response")
        except (
            httpx.HTTPError,
            ValueError,
            KeyError,
            IndexError,
            TypeError,
            AttributeError,
        ) as exc:
            detail = (
                f"HTTP {exc.response.status_code}"
                if isinstance(exc, httpx.HTTPStatusError)
                else type(exc).__name__
            )
            print(f"FAIL {name} ({detail})")
            failed.append(name)
            return None
        print(f"OK   {name}")
        return result

    await probe("Prism", client.score("nginx_502", "Restart Nginx", "restart_nginx"))
    await probe(
        "105B", client.diagnose("Nginx returned 502 after a stale upstream socket.")
    )
    audio = await probe("Bulbul", client.speak("Check status."))
    if audio:
        await probe("Saaras", client.transcribe(audio, "audio/wav"))
    else:
        print("SKIP Saaras needs a Bulbul sample.")
    print("Voice Agents and phone numbers require a separate provisioning check.")
    return int(bool(failed))


if __name__ == "__main__":
    raise SystemExit(asyncio.run(main()))
