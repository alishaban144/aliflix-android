#!/usr/bin/env python3
"""Pre-release live provider-health probe for Aliflix streaming sources.

Checks pure-HTTP catalogues (Punkflix, VixSrc, Filmo, AniWorld, Serienstream,
HiMovies, CineGo, Ramoflix, Miruro, CineJoy API) and WebView embed origins
(Flixer, Atlantic, ArrowTV, Moviepire, Movy) concurrently across
non-trivial movies, TV series, anime, and Indian titles.

Never bypasses CAPTCHAs, Turnstile, proof-of-work gates, or anti-scraping blocks;
any gated origin is reported explicitly as GATED.
"""

from __future__ import annotations

import argparse
import base64
import concurrent.futures
import dataclasses
import html
import json
import os
import re
import ssl
import sys
import time
import unicodedata
import urllib.error
import urllib.parse
import urllib.request
from pathlib import Path
from typing import Any

BROWSER_UA = (
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) "
    "AppleWebKit/537.36 (KHTML, like Gecko) Chrome/137.0.0.0 Safari/537.36"
)
MOBILE_UA = (
    "Mozilla/5.0 (Linux; Android 15) AppleWebKit/537.36 "
    "Chrome/131.0.0.0 Mobile Safari/537.36"
)

GATED_MARKERS = (
    "cf-turnstile",
    "challenges.cloudflare.com",
    "anubis",
    "framebridge",
    "just a moment...",
    "attention required! | cloudflare",
    "verify you are human",
)


@dataclasses.dataclass(frozen=True)
class ProbeTitle:
    kind: str  # "movie" | "tv" | "anime" | "indian"
    tmdb_id: int
    title: str
    year: str
    orig_lang: str
    imdb_id: str = ""
    season: int = 1
    episode: int = 1
    runtime_min: int = 0


DEFAULT_TITLES: list[ProbeTitle] = [
    ProbeTitle("movie", 14024, "Raise Your Voice", "2004", "en", "tt0361696", runtime_min=107),
    ProbeTitle("movie", 14784, "The Fall", "2006", "en", "tt0460791", runtime_min=117),
    ProbeTitle("indian", 20453, "3 Idiots", "2009", "hi", "tt1187043", runtime_min=170),
    ProbeTitle("tv", 70523, "Dark", "2017", "de", "tt5753856", season=1, episode=1, runtime_min=52),
    ProbeTitle("tv", 54344, "The Leftovers", "2014", "en", "tt2699128", season=1, episode=1, runtime_min=72),
    ProbeTitle("anime", 209867, "Frieren: Beyond Journey's End", "2023", "ja", "tt22248376", season=1, episode=1, runtime_min=24),
]

QUICK_TITLES: list[ProbeTitle] = [
    DEFAULT_TITLES[0],  # Raise Your Voice
    DEFAULT_TITLES[2],  # 3 Idiots
    DEFAULT_TITLES[3],  # Dark S1E1
    DEFAULT_TITLES[5],  # Frieren S1E1
]


@dataclasses.dataclass
class ProbeResult:
    provider: str
    title: str
    category: str
    status: str  # OK | GATED | MISS | ERROR | WARN
    http_code: int
    elapsed_ms: int
    audio: str = ""
    resolution: str = ""
    duration_min: str = ""
    detail: str = ""


class NoRedirectHandler(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


def _norm(text: str) -> str:
    decomposed = unicodedata.normalize("NFKD", text.lower())
    stripped = "".join(ch for ch in decomposed if unicodedata.category(ch) != "Mn")
    return re.sub(r"[^\w]", "", stripped, flags=re.UNICODE).replace("_", "")


def _slug(text: str) -> str:
    decomposed = unicodedata.normalize("NFKD", text.lower())
    stripped = "".join(ch for ch in decomposed if unicodedata.category(ch) != "Mn")
    return re.sub(r"[^a-z0-9]+", "-", stripped).strip("-")


def _has_gate_marker(text: str) -> bool:
    low = text[:32000].lower()
    return any(marker in low for marker in GATED_MARKERS)


def http_fetch(
    url: str,
    referer: str = "",
    origin: str = "",
    ua: str = BROWSER_UA,
    accept: str = "*/*",
    timeout: float = 10.0,
    method: str = "GET",
    body: bytes | None = None,
    extra_headers: dict[str, str] | None = None,
    follow_redirects: bool = True,
    max_bytes: int = 2_000_000,
) -> tuple[int, str, dict[str, str], bytes]:
    headers = {"User-Agent": ua, "Accept": accept}
    if referer:
        headers["Referer"] = referer
    if origin:
        headers["Origin"] = origin
    if extra_headers:
        headers.update(extra_headers)
    req = urllib.request.Request(url, data=body, headers=headers, method=method)
    ctx = ssl.create_default_context()
    handlers: list[Any] = [urllib.request.HTTPSHandler(context=ctx)]
    if not follow_redirects:
        handlers.append(NoRedirectHandler())
    opener = urllib.request.build_opener(*handlers)
    try:
        with opener.open(req, timeout=timeout) as resp:
            raw = resp.read(max_bytes)
            hdrs = {k.lower(): v for k, v in resp.headers.items()}
            return resp.getcode(), resp.geturl(), hdrs, raw
    except urllib.error.HTTPError as err:
        raw = b""
        try:
            raw = err.read(65536)
        except Exception:
            pass
        hdrs = {k.lower(): v for k, v in err.headers.items()} if err.headers else {}
        return err.code, err.geturl(), hdrs, raw


def inspect_hls_manifest(
    url: str,
    referer: str,
    origin: str = "",
    ua: str = BROWSER_UA,
    timeout: float = 8.0,
) -> tuple[int, str, str, str, str]:
    """Returns (http_code, audio_langs, best_resolution, duration_min, note)."""
    code, final_url, _, raw = http_fetch(url, referer=referer, origin=origin, ua=ua, timeout=timeout)
    if code not in range(200, 300):
        return code, "", "", "", f"manifest HTTP {code}"
    text = raw.decode("utf-8", errors="replace")
    if not text.lstrip().startswith("#EXTM3U"):
        return code, "", "", "", "not #EXTM3U"

    audios = sorted(
        {
            m.group(1).lower()
            for m in re.finditer(r'#EXT-X-MEDIA:[^\n]*TYPE=AUDIO[^\n]*LANGUAGE="([^"]+)"', text, re.I)
        }
    )
    heights = [int(m.group(1)) for m in re.finditer(r"RESOLUTION=\d+x(\d+)", text, re.I)]
    best_res = f"{max(heights)}p" if heights else ""

    dur_sec = sum(float(m.group(1)) for m in re.finditer(r"#EXTINF:([0-9]+(?:\.[0-9]+)?)", text))
    if dur_sec <= 0:
        # Master playlist: fetch first variant to inspect duration/segments.
        variant = None
        expect = False
        for line in text.splitlines():
            s = line.strip()
            if s.upper().startswith("#EXT-X-STREAM-INF:"):
                expect = True
                continue
            if expect and s and not s.startswith("#"):
                variant = urllib.parse.urljoin(final_url, s)
                break
        if variant:
            vcode, _, _, vraw = http_fetch(variant, referer=referer, origin=origin, ua=ua, timeout=timeout)
            if vcode not in range(200, 300):
                return vcode, ",".join(audios), best_res, "", f"variant HTTP {vcode}"
            vtext = vraw.decode("utf-8", errors="replace")
            if "#EXTINF:" not in vtext:
                return vcode, ",".join(audios), best_res, "", "variant missing #EXTINF"
            dur_sec = sum(float(m.group(1)) for m in re.finditer(r"#EXTINF:([0-9]+(?:\.[0-9]+)?)", vtext))
    dur_str = f"{dur_sec / 60.0:.0f}m" if dur_sec > 30 else ""
    return code, ",".join(audios), best_res, dur_str, "hls ok"


def decode_voe_json(html_text: str) -> dict[str, Any] | None:
    for m in re.finditer(r'<script[^>]*type=["\']application/json["\'][^>]*>(.*?)</script>', html_text, re.I | re.S):
        try:
            arr = json.loads(m.group(1).strip())
            if not isinstance(arr, list) or not arr or not isinstance(arr[0], str):
                continue
            raw = arr[0]
            rot = []
            for ch in raw:
                if "a" <= ch <= "z":
                    rot.append(chr(ord("a") + (ord(ch) - ord("a") + 13) % 26))
                elif "A" <= ch <= "Z":
                    rot.append(chr(ord("A") + (ord(ch) - ord("A") + 13) % 26))
                else:
                    rot.append(ch)
            cleaned = "".join(rot)
            for junk in ("@$", "^^", "~@", "%?", "*~", "!!", "#&"):
                cleaned = cleaned.replace(junk, "")
            b1 = base64.b64decode(cleaned).decode("latin-1")
            shifted = "".join(chr(ord(c) - 3) for c in b1)[::-1]
            return json.loads(base64.b64decode(shifted).decode("utf-8"))
        except Exception:
            continue
    return None


def probe_punkflix(t: ProbeTitle, timeout: float) -> ProbeResult:
    t0 = time.monotonic()
    path = f"tv/{t.tmdb_id}/{t.season}/{t.episode}.json" if t.kind in ("tv", "anime") else f"movie/{t.tmdb_id}.json"
    url = f"https://punkflix.net/{path}"
    try:
        code, _, _, raw = http_fetch(
            url,
            referer="https://player.vidcine.net/",
            origin="https://player.vidcine.net",
            accept="application/json,*/*",
            timeout=timeout,
        )
        ms = int((time.monotonic() - t0) * 1000)
        if code == 404:
            return ProbeResult("Punkflix", t.title, t.kind, "MISS", code, ms, detail="404 not indexed")
        if code not in range(200, 300):
            return ProbeResult("Punkflix", t.title, t.kind, "ERROR", code, ms, detail=f"HTTP {code}")
        data = json.loads(raw.decode("utf-8", errors="replace"))
        stream_obj = data.get("stream") if isinstance(data.get("stream"), dict) else {}
        stream_url = str(stream_obj.get("hls") or stream_obj.get("original") or "").strip()
        audio_arr = data.get("audio") if isinstance(data.get("audio"), list) else []
        audio = ",".join(
            sorted({str(a.get("language", "")).strip().lower() for a in audio_arr if isinstance(a, dict) and a.get("language")})
        )
        dur_ms = data.get("duration_ms") or 0
        dur_min = f"{dur_ms / 60000.0:.0f}m" if isinstance(dur_ms, (int, float)) and dur_ms > 30000 else ""
        res_hint = ""
        qual = data.get("quality") if isinstance(data.get("quality"), dict) else {}
        if qual.get("resolution"):
            m_h = re.search(r"x(\d+)", str(qual["resolution"]))
            if m_h:
                res_hint = f"{m_h.group(1)}p"
        if not stream_url.startswith("http"):
            return ProbeResult("Punkflix", t.title, t.kind, "MISS", code, ms, detail="no stream url")
        if ".m3u8" in stream_url.split("?")[0].lower() or stream_obj.get("hls"):
            mcode, maudio, mres, mdur, mnote = inspect_hls_manifest(
                stream_url,
                referer="https://player.vidcine.net/",
                origin="https://player.vidcine.net",
                timeout=timeout,
            )
            ms = int((time.monotonic() - t0) * 1000)
            dur_val = mdur or dur_min
            status = "OK" if mcode in range(200, 300) and mnote == "hls ok" else "ERROR"
            detail = mnote
            if status == "OK" and t.runtime_min >= 15 and dur_val.endswith("m"):
                actual_min = int(dur_val[:-1])
                tol = max(3, int(t.runtime_min * 0.25))
                if abs(actual_min - t.runtime_min) > tol:
                    status = "WARN"
                    detail = f"duration mismatch ({actual_min}m vs {t.runtime_min}m)"
            return ProbeResult(
                "Punkflix",
                t.title,
                t.kind,
                status,
                mcode,
                ms,
                audio=maudio or audio,
                resolution=mres or res_hint,
                duration_min=dur_val,
                detail=detail,
            )
        # Direct MP4/MOV range probe
        rcode, _, rhdrs, _ = http_fetch(
            stream_url,
            referer="https://player.vidcine.net/",
            origin="https://player.vidcine.net",
            extra_headers={"Range": "bytes=0-1023"},
            timeout=timeout,
            max_bytes=2048,
        )
        ms = int((time.monotonic() - t0) * 1000)
        ctype = rhdrs.get("content-type", "")
        ok = rcode in (200, 206) and not ctype.startswith("text/")
        return ProbeResult(
            "Punkflix",
            t.title,
            t.kind,
            "OK" if ok else "ERROR",
            rcode,
            ms,
            audio=audio,
            resolution=res_hint,
            duration_min=dur_min,
            detail="direct media ok" if ok else f"range HTTP {rcode}",
        )
    except Exception as exc:
        return ProbeResult("Punkflix", t.title, t.kind, "ERROR", 0, int((time.monotonic() - t0) * 1000), detail=str(exc)[:80])


def probe_vixsrc(t: ProbeTitle, timeout: float) -> ProbeResult:
    t0 = time.monotonic()
    api = (
        f"https://vixsrc.to/api/tv/{t.tmdb_id}/{t.season}/{t.episode}"
        if t.kind in ("tv", "anime")
        else f"https://vixsrc.to/api/movie/{t.tmdb_id}"
    )
    try:
        code, _, _, raw = http_fetch(
            api, referer="https://vixsrc.to/", origin="https://vixsrc.to", accept="application/json,*/*", timeout=timeout
        )
        if code == 404:
            return ProbeResult("VixSrc", t.title, t.kind, "MISS", code, int((time.monotonic() - t0) * 1000), detail="404 not indexed")
        if code not in range(200, 300):
            return ProbeResult("VixSrc", t.title, t.kind, "ERROR", code, int((time.monotonic() - t0) * 1000), detail=f"api HTTP {code}")
        src = json.loads(raw.decode("utf-8", errors="replace")).get("src", "")
        if not src:
            return ProbeResult("VixSrc", t.title, t.kind, "MISS", code, int((time.monotonic() - t0) * 1000), detail="empty src")
        embed_url = urllib.parse.urljoin("https://vixsrc.to/", src)
        ecode, final_embed, _, eraw = http_fetch(embed_url, referer="https://vixsrc.to/", accept="text/html,*/*", timeout=timeout)
        etext = eraw.decode("utf-8", errors="replace")
        if ecode not in range(200, 300):
            return ProbeResult("VixSrc", t.title, t.kind, "ERROR", ecode, int((time.monotonic() - t0) * 1000), detail=f"embed HTTP {ecode}")
        mp_idx = etext.find("window.masterPlaylist")
        mp_slice = etext[mp_idx:mp_idx + 800] if mp_idx >= 0 else ""
        m_url = re.search(r"url\s*:\s*['\"](https://[^'\"]+)['\"]", mp_slice)
        m_tok = re.search(r"['\"]token['\"]\s*:\s*['\"]([^'\"]+)['\"]", mp_slice)
        m_exp = re.search(r"['\"]expires['\"]\s*:\s*['\"](\d+)['\"]", mp_slice)
        if not (m_url and m_tok and m_exp):
            return ProbeResult("VixSrc", t.title, t.kind, "ERROR", ecode, int((time.monotonic() - t0) * 1000), detail="masterPlaylist regex miss")
        can_fhd = bool(re.search(r"window\.canPlayFHD\s*=\s*true\b", etext))
        sep = "&" if "?" in m_url.group(1) else "?"
        master = f"{m_url.group(1)}{sep}token={urllib.parse.quote(m_tok.group(1))}&expires={m_exp.group(1)}{'&h=1' if can_fhd else ''}"
        mcode, maudio, mres, mdur, mnote = inspect_hls_manifest(
            master, referer=final_embed, origin="https://vixsrc.to", timeout=timeout
        )
        ms = int((time.monotonic() - t0) * 1000)
        status = "OK" if mcode in range(200, 300) and mnote == "hls ok" else "ERROR"
        return ProbeResult("VixSrc", t.title, t.kind, status, mcode, ms, audio=maudio, resolution=mres, duration_min=mdur, detail=mnote)
    except Exception as exc:
        return ProbeResult("VixSrc", t.title, t.kind, "ERROR", 0, int((time.monotonic() - t0) * 1000), detail=str(exc)[:80])


def probe_filmo(t: ProbeTitle, timeout: float) -> ProbeResult:
    t0 = time.monotonic()
    base = "https://filmo.to"
    try:
        q = urllib.parse.quote(t.title)
        code, _, _, raw = http_fetch(f"{base}/search/suggest?q={q}", referer=base, ua=MOBILE_UA, accept="application/json,*/*", timeout=timeout)
        if code not in range(200, 300):
            return ProbeResult("Filmo", t.title, t.kind, "ERROR", code, int((time.monotonic() - t0) * 1000), detail=f"suggest HTTP {code}")
        movies = json.loads(raw.decode("utf-8", errors="replace")).get("movies") or []
        if not movies:
            return ProbeResult("Filmo", t.title, t.kind, "MISS", code, int((time.monotonic() - t0) * 1000), detail="not in suggest")
        matched_doc = ""
        matched_url = ""
        for item in movies[:6]:
            href = urllib.parse.urljoin(base, str(item.get("url", "")))
            pcode, purl, _, praw = http_fetch(href, referer=base, ua=MOBILE_UA, accept="text/html,*/*", timeout=timeout)
            if pcode not in range(200, 300):
                continue
            ptxt = praw.decode("utf-8", errors="replace")
            h1 = re.search(r"<h1[^>]*>(.*?)</h1>", ptxt, re.I | re.S)
            h1_clean = html.unescape(re.sub(r"<[^>]+>", "", h1.group(1))).strip() if h1 else ""
            if _norm(h1_clean) == _norm(t.title) and (not t.year or t.year in ptxt):
                matched_doc = ptxt
                matched_url = purl
                break
        ms = int((time.monotonic() - t0) * 1000)
        if not matched_doc:
            return ProbeResult("Filmo", t.title, t.kind, "MISS", code, ms, detail="no year-verified match")
        chips = re.findall(r'data-provider-chip[^>]*data-p="([^"]+)"', matched_doc)
        has_csrf = 'name="csrf-token"' in matched_doc or "name='csrf-token'" in matched_doc
        langs = sorted({
            re.sub(r"\s+", " ", html.unescape(m.group(1))).strip().lower()
            for m in re.finditer(r'provider-row__lang[^>]*>(.*?)<', matched_doc, re.I | re.S)
            if re.sub(r"\s+", " ", html.unescape(m.group(1))).strip()
        })
        if not chips or not has_csrf:
            return ProbeResult("Filmo", t.title, t.kind, "WARN", 200, ms, audio=",".join(langs), detail=f"chips={len(chips)} csrf={has_csrf}")
        return ProbeResult("Filmo", t.title, t.kind, "OK", 200, ms, audio=",".join(langs), detail=f"chips={len(chips)} url={urllib.parse.urlparse(matched_url).path}")
    except Exception as exc:
        return ProbeResult("Filmo", t.title, t.kind, "ERROR", 0, int((time.monotonic() - t0) * 1000), detail=str(exc)[:80])


def probe_serienstream(t: ProbeTitle, timeout: float) -> ProbeResult:
    t0 = time.monotonic()
    base = "https://serienstream.to"
    try:
        slug = _slug(t.title)
        ep_url = f"{base}/serie/{slug}/staffel-{t.season}/episode-{t.episode}"
        code, final_url, _, raw = http_fetch(ep_url, referer=base, ua=MOBILE_UA, accept="text/html,*/*", timeout=timeout)
        text = raw.decode("utf-8", errors="replace")
        ms = int((time.monotonic() - t0) * 1000)
        if code == 403 or _has_gate_marker(text):
            return ProbeResult("Serienstream", t.title, t.kind, "GATED", code, ms, detail="verification/gate")
        if code == 404:
            return ProbeResult("Serienstream", t.title, t.kind, "MISS", code, ms, detail="404 slug miss")
        if code not in range(200, 300):
            return ProbeResult("Serienstream", t.title, t.kind, "ERROR", code, ms, detail=f"HTTP {code}")
        voe_matches = re.findall(
            r'data-provider-name="VOE"[^>]*data-language-id="(\d+)"[^>]*data-play-url="([^"]+)"|'
            r'data-play-url="([^"]+)"[^>]*data-provider-name="VOE"[^>]*data-language-id="(\d+)"|'
            r'data-language-id="(\d+)"[^>]*data-provider-name="VOE"[^>]*data-play-url="([^"]+)"',
            text,
            re.I,
        )
        # Fallback attribute scan per button tag inside #episode-links
        langs: set[str] = set()
        play_urls: list[str] = []
        for tag in re.findall(r"<[^>]+data-play-url=[^>]+>", text, re.I):
            if 'data-provider-name="VOE"' not in tag and "data-provider-name='VOE'" not in tag:
                continue
            m_lang = re.search(r'data-language-id=["\'](\d+)["\']', tag)
            m_url = re.search(r'data-play-url=["\']([^"\']+)["\']', tag)
            if m_lang and m_url:
                lang = {"1": "de", "2": "en"}.get(m_lang.group(1), "")
                if lang:
                    langs.add(lang)
                    play_urls.append(urllib.parse.urljoin(final_url, html.unescape(m_url.group(1))))
        if not play_urls:
            return ProbeResult("Serienstream", t.title, t.kind, "MISS", code, ms, detail="no VOE episode links")
        # Probe first /r redirect -> VOE decode
        rcode, rfinal, _, rraw = http_fetch(play_urls[0], referer=final_url, ua=MOBILE_UA, accept="text/html,*/*", timeout=timeout)
        rtext = rraw.decode("utf-8", errors="replace")
        ms = int((time.monotonic() - t0) * 1000)
        if rcode == 403 or "framebridge" in rtext.lower():
            return ProbeResult("Serienstream", t.title, t.kind, "GATED", rcode, ms, audio=",".join(sorted(langs)), detail="frameBridge/403")
        relay = re.search(r"window\.location\.href\s*=\s*['\"](https://[^'\"]+)['\"]", rtext)
        if relay:
            rcode, rfinal, _, rraw = http_fetch(relay.group(1), referer=play_urls[0], ua=MOBILE_UA, accept="text/html,*/*", timeout=timeout)
            rtext = rraw.decode("utf-8", errors="replace")
        cfg = decode_voe_json(rtext)
        if cfg and cfg.get("source"):
            src = str(cfg["source"])
            mcode, maudio, mres, mdur, mnote = inspect_hls_manifest(src, referer=rfinal, ua=MOBILE_UA, timeout=timeout)
            ms = int((time.monotonic() - t0) * 1000)
            st = "OK" if mcode in range(200, 300) else "WARN"
            return ProbeResult("Serienstream", t.title, t.kind, st, mcode, ms, audio=",".join(sorted(langs)) or maudio, resolution=mres, duration_min=mdur, detail=f"VOE {mnote}")
        return ProbeResult("Serienstream", t.title, t.kind, "WARN", rcode, ms, audio=",".join(sorted(langs)), detail=f"VOE links={len(play_urls)}, decode skipped")
    except Exception as exc:
        return ProbeResult("Serienstream", t.title, t.kind, "ERROR", 0, int((time.monotonic() - t0) * 1000), detail=str(exc)[:80])


def probe_aniworld(t: ProbeTitle, timeout: float) -> ProbeResult:
    t0 = time.monotonic()
    base = "https://aniworld.to"
    try:
        q = urllib.parse.quote(t.title.split(":")[0])
        code, final_url, _, raw = http_fetch(f"{base}/suche?term={q}", referer=base, ua=MOBILE_UA, accept="text/html,*/*", timeout=timeout)
        text = raw.decode("utf-8", errors="replace")
        ms = int((time.monotonic() - t0) * 1000)
        if code == 403 or _has_gate_marker(text):
            return ProbeResult("AniWorld", t.title, t.kind, "GATED", code, ms, detail="Cloudflare/gate")
        if code not in range(200, 300):
            return ProbeResult("AniWorld", t.title, t.kind, "ERROR", code, ms, detail=f"search HTTP {code}")
        hrefs = list(dict.fromkeys(re.findall(r'href="(/anime/(?:stream/)?[^"/]+)"', text)))
        if not hrefs:
            return ProbeResult("AniWorld", t.title, t.kind, "MISS", code, ms, detail="no anime hits")
        want_slug = _slug(t.title.split(":")[0])
        matched_href = next((h for h in hrefs if want_slug and want_slug in h.lower()), hrefs[0])
        ep_url = f"{base}{matched_href}/staffel-{t.season}/episode-{t.episode}"
        ecode, efinal, _, eraw = http_fetch(ep_url, referer=final_url, ua=MOBILE_UA, accept="text/html,*/*", timeout=timeout)
        etext = eraw.decode("utf-8", errors="replace")
        ms = int((time.monotonic() - t0) * 1000)
        if ecode not in range(200, 300):
            return ProbeResult("AniWorld", t.title, t.kind, "WARN", ecode, ms, detail=f"ep HTTP {ecode}")
        hosts = re.findall(r'data-provider-name="([^"]+)"', etext)
        tracks = sorted(set(re.findall(r'data-track-key="([^"]+)"', etext)))
        if not hosts:
            hosts = re.findall(r"<h4>([^<]+)</h4>", etext)
        st = "OK" if hosts else "MISS"
        return ProbeResult("AniWorld", t.title, t.kind, st, ecode, ms, audio=",".join(tracks), detail=f"hosts={','.join(sorted(set(hosts))[:4])}")
    except Exception as exc:
        return ProbeResult("AniWorld", t.title, t.kind, "ERROR", 0, int((time.monotonic() - t0) * 1000), detail=str(exc)[:80])


def probe_miruro(t: ProbeTitle, timeout: float) -> ProbeResult:
    t0 = time.monotonic()
    base = "https://www.miruro.tv"
    try:
        code, _, _, raw = http_fetch(f"{base}/sitemaps/anime.xml", referer=f"{base}/", timeout=timeout, max_bytes=4_000_000)
        ms = int((time.monotonic() - t0) * 1000)
        if code not in range(200, 300):
            return ProbeResult("Miruro", t.title, t.kind, "ERROR", code, ms, detail=f"sitemap HTTP {code}")
        xml = raw.decode("utf-8", errors="replace")
        # Miruro sitemap uses 32-character alphanumeric IDs: /info/<32-char-id>/<slug>
        tokens = [tok for tok in _slug(t.title.split(":")[0]).split("-") if len(tok) >= 4]
        found = None
        for tok in tokens or [_slug(t.title)]:
            m = re.search(rf"/info/([A-Za-z0-9_-]{{32}})/([^<\"']*{re.escape(tok)}[^<\"']*)", xml, re.I)
            if m:
                found = m
                break
        if not found:
            total_entries = len(re.findall(r"/info/[A-Za-z0-9_-]{32}/", xml))
            return ProbeResult("Miruro", t.title, t.kind, "OK" if total_entries > 1000 else "MISS", code, ms, detail=f"sitemap alive ({total_entries} entries)")
        aid, slug = found.group(1), found.group(2).strip("/")
        icode, _, _, _ = http_fetch(f"{base}/info/{aid}/{slug}", referer=f"{base}/", timeout=timeout)
        ms = int((time.monotonic() - t0) * 1000)
        return ProbeResult("Miruro", t.title, t.kind, "OK" if icode in range(200, 300) else "ERROR", icode, ms, detail=f"info/{aid[:8]}../{slug[:22]}")
    except Exception as exc:
        return ProbeResult("Miruro", t.title, t.kind, "ERROR", 0, int((time.monotonic() - t0) * 1000), detail=str(exc)[:80])


def probe_himovies(t: ProbeTitle, timeout: float) -> ProbeResult:
    t0 = time.monotonic()
    base = "https://himovies.bz"
    try:
        q = _slug(t.title) or urllib.parse.quote_plus(t.title.strip()).lower().replace("+", "-")
        code, _, _, raw = http_fetch(f"{base}/search/{q}", referer=base, ua=MOBILE_UA, accept="text/html,*/*", timeout=timeout)
        text = raw.decode("utf-8", errors="replace")
        ms = int((time.monotonic() - t0) * 1000)
        if code == 403 or _has_gate_marker(text):
            return ProbeResult("HiMovies", t.title, t.kind, "GATED", code, ms, detail="Cloudflare/gate")
        if code not in range(200, 300):
            return ProbeResult("HiMovies", t.title, t.kind, "ERROR", code, ms, detail=f"HTTP {code}")
        kind = "movie" if t.kind in ("movie", "indian") else "tv"
        target_norm = _norm(t.title)
        matched_href = ""
        matched_id = ""
        for card in re.findall(r'<div[^>]*class="[^"]*flw-item[^"]*"[^>]*>(.*?)</div>\s*</div>', text, re.S | re.I):
            am = re.search(rf'href="(?:https://himovies\.bz)?(/{kind}/[^"]+-([A-Za-z0-9]{{3,40}}))"[^>]*>([^<]+)<', card, re.I)
            if am and _norm(html.unescape(am.group(3))) == target_norm:
                matched_href, matched_id = am.group(1), am.group(2)
                break
        if not matched_id:
            for am in re.finditer(rf'href="(?:https://himovies\.bz)?(/{kind}/[^"]+-([A-Za-z0-9]{{3,40}}))"[^>]*title="([^"]+)"', text, re.I):
                if _norm(html.unescape(am.group(3))) == target_norm:
                    matched_href, matched_id = am.group(1), am.group(2)
                    break
        if not matched_id:
            return ProbeResult("HiMovies", t.title, t.kind, "MISS", code, ms, detail="no exact title match")
        if kind == "movie":
            scode, _, _, sraw = http_fetch(f"{base}/ajax/episode/list/{matched_id}", referer=f"{base}{matched_href}", ua=MOBILE_UA, timeout=timeout)
            stxt = sraw.decode("utf-8", errors="replace")
            servers = re.findall(r'<a[^>]*class="[^"]*link-item[^"]*"[^>]*>(.*?)</a>', stxt, re.S | re.I)
            names = [re.sub(r"\s+", " ", re.sub(r"<[^>]+>", "", n)).strip() for n in servers]
            names = [n for n in names if n]
            ms = int((time.monotonic() - t0) * 1000)
            return ProbeResult("HiMovies", t.title, t.kind, "OK" if names else "MISS", scode, ms, detail=f"servers={','.join(names[:4])}")
        return ProbeResult("HiMovies", t.title, t.kind, "OK", code, ms, detail=f"id={matched_id}")
    except Exception as exc:
        return ProbeResult("HiMovies", t.title, t.kind, "ERROR", 0, int((time.monotonic() - t0) * 1000), detail=str(exc)[:80])


def probe_cinego(t: ProbeTitle, timeout: float) -> ProbeResult:
    t0 = time.monotonic()
    base = "https://cinego.ws"
    try:
        q = urllib.parse.quote(t.title.strip())
        code, _, _, raw = http_fetch(f"{base}/search?keyword={q}", referer=base, ua=MOBILE_UA, accept="text/html,*/*", timeout=timeout)
        text = raw.decode("utf-8", errors="replace")
        ms = int((time.monotonic() - t0) * 1000)
        if code == 403 or _has_gate_marker(text):
            return ProbeResult("CineGo", t.title, t.kind, "GATED", code, ms, detail="Cloudflare/gate")
        if code not in range(200, 300):
            return ProbeResult("CineGo", t.title, t.kind, "ERROR", code, ms, detail=f"HTTP {code}")
        kind = "movie" if t.kind in ("movie", "indian") else "series"
        target_norm = _norm(t.title)
        matched_href = ""
        for am in re.finditer(rf'href="(?:https://cinego\.ws)?(/{kind}/[^"]+)"[^>]*>([^<]+)<', text, re.I):
            if _norm(html.unescape(am.group(2))) == target_norm:
                matched_href = am.group(1)
                break
        if not matched_href:
            for am in re.finditer(rf'href="(?:https://cinego\.ws)?(/{kind}/[^"]+)"[^>]*title="([^"]+)"', text, re.I):
                if _norm(html.unescape(am.group(2))) == target_norm:
                    matched_href = am.group(1)
                    break
        if not matched_href:
            return ProbeResult("CineGo", t.title, t.kind, "MISS", code, ms, detail="no exact title match")
        return ProbeResult("CineGo", t.title, t.kind, "OK", code, ms, detail=matched_href[:42])
    except Exception as exc:
        return ProbeResult("CineGo", t.title, t.kind, "ERROR", 0, int((time.monotonic() - t0) * 1000), detail=str(exc)[:80])


def probe_ramoflix(t: ProbeTitle, timeout: float) -> ProbeResult:
    t0 = time.monotonic()
    base = "https://ramoflix.org"
    try:
        q = urllib.parse.quote(t.title)
        code, _, _, raw = http_fetch(f"{base}/?s={q}", referer=base, timeout=timeout)
        text = raw.decode("utf-8", errors="replace")
        ms = int((time.monotonic() - t0) * 1000)
        if code == 403 or _has_gate_marker(text):
            return ProbeResult("Ramoflix", t.title, t.kind, "GATED", code, ms, detail="Cloudflare/gate")
        if code not in range(200, 300):
            return ProbeResult("Ramoflix", t.title, t.kind, "ERROR", code, ms, detail=f"HTTP {code}")
        hits = list(dict.fromkeys(re.findall(r'href="(https://ramoflix\.org/[a-z0-9][^"/?#]+/)"', text, re.I)))
        hits = [h for h in hits if not any(x in h for x in ("/category/", "/genre/", "/tag/", "/wp-", "/page/"))]
        matched_page = ""
        for hit in hits[:5]:
            pcode, purl, _, praw = http_fetch(hit, referer=f"{base}/?s={q}", timeout=timeout)
            if pcode not in range(200, 300):
                continue
            ptxt = praw.decode("utf-8", errors="replace")
            if f'"{t.tmdb_id}"' in ptxt or f":{t.tmdb_id}" in ptxt:
                matched_page = urllib.parse.urlparse(purl).path
                break
        ms = int((time.monotonic() - t0) * 1000)
        return ProbeResult("Ramoflix", t.title, t.kind, "OK" if matched_page else "MISS", code, ms, detail=matched_page or f"0/{len(hits)} tmdb matches")
    except Exception as exc:
        return ProbeResult("Ramoflix", t.title, t.kind, "ERROR", 0, int((time.monotonic() - t0) * 1000), detail=str(exc)[:80])


def probe_cinejoy_api(timeout: float) -> ProbeResult:
    t0 = time.monotonic()
    try:
        code, _, _, raw = http_fetch(
            "https://api.wing.st/servers",
            referer="https://cinejoy.pk/",
            origin="https://cinejoy.pk",
            accept="application/json,*/*",
            timeout=timeout,
        )
        ms = int((time.monotonic() - t0) * 1000)
        if code not in range(200, 300):
            return ProbeResult("CineJoy", "Server List", "api", "ERROR", code, ms, detail=f"HTTP {code}")
        servers = [s.get("name", "") for s in json.loads(raw.decode("utf-8", errors="replace")).get("servers", []) if isinstance(s, dict)]
        return ProbeResult("CineJoy", "Server List", "api", "OK" if servers else "WARN", code, ms, detail=f"servers={','.join(servers[:6])}")
    except Exception as exc:
        return ProbeResult("CineJoy", "Server List", "api", "ERROR", 0, int((time.monotonic() - t0) * 1000), detail=str(exc)[:80])


def probe_webview_origin(name: str, url: str, referer: str, title: str, timeout: float) -> ProbeResult:
    t0 = time.monotonic()
    try:
        code, _, _, raw = http_fetch(url, referer=referer, accept="text/html,*/*", timeout=timeout, max_bytes=128_000)
        text = raw.decode("utf-8", errors="replace")
        ms = int((time.monotonic() - t0) * 1000)
        if _has_gate_marker(text):
            return ProbeResult(name, title, "webview", "GATED", code, ms, detail="challenge marker")
        if code in range(200, 400):
            return ProbeResult(name, title, "webview", "OK", code, ms, detail=f"origin alive ({len(raw)}B)")
        return ProbeResult(name, title, "webview", "ERROR", code, ms, detail=f"HTTP {code}")
    except Exception as exc:
        return ProbeResult(name, title, "webview", "ERROR", 0, int((time.monotonic() - t0) * 1000), detail=str(exc)[:80])


def build_jobs(titles: list[ProbeTitle], timeout: float) -> list[tuple[str, Any]]:
    jobs: list[tuple[str, Any]] = [("CineJoy", lambda: probe_cinejoy_api(timeout))]
    for t in titles:
        jobs.append((f"Punkflix:{t.title}", lambda t=t: probe_punkflix(t, timeout)))
        jobs.append((f"VixSrc:{t.title}", lambda t=t: probe_vixsrc(t, timeout)))
        if t.kind in ("movie", "indian"):
            jobs.append((f"Filmo:{t.title}", lambda t=t: probe_filmo(t, timeout)))
        if t.kind == "tv":
            jobs.append((f"Serienstream:{t.title}", lambda t=t: probe_serienstream(t, timeout)))
        if t.kind == "anime":
            jobs.append((f"AniWorld:{t.title}", lambda t=t: probe_aniworld(t, timeout)))
            jobs.append((f"Miruro:{t.title}", lambda t=t: probe_miruro(t, timeout)))
        if t.kind in ("movie", "indian", "tv"):
            jobs.append((f"HiMovies:{t.title}", lambda t=t: probe_himovies(t, timeout)))
            jobs.append((f"CineGo:{t.title}", lambda t=t: probe_cinego(t, timeout)))
            jobs.append((f"Ramoflix:{t.title}", lambda t=t: probe_ramoflix(t, timeout)))

    sample = titles[0]
    route = f"movie/{sample.tmdb_id}"
    for name, url, ref in [
        ("Flixer", f"https://flixer.gd/watch/{route}", "https://flixer.gd/"),
        ("Atlantic", f"https://atlantic.bz/embed/{route}", "https://atlantic.bz/"),
        ("ArrowTV", f"https://arrowtv.net/watch/{route}", "https://arrowtv.net/"),
        ("Moviepire", f"https://moviepire.ru/watch/{sample.tmdb_id}", "https://moviepire.ru/"),
        ("Movy", f"https://www.movy.sc/{route}?play=true", "https://www.movy.sc/"),
    ]:
        jobs.append((f"{name}:origin", lambda n=name, u=url, r=ref: probe_webview_origin(n, u, r, sample.title, timeout)))
    return jobs


def print_report(results: list[ProbeResult], total_ms: int) -> None:
    cols = ("PROVIDER", "TITLE", "STATUS", "HTTP", "MS", "AUDIO", "RES", "DUR", "DETAIL")
    rows = [
        (
            r.provider,
            r.title[:22],
            r.status,
            str(r.http_code),
            str(r.elapsed_ms),
            r.audio[:12],
            r.resolution,
            r.duration_min,
            r.detail[:40],
        )
        for r in results
    ]
    widths = [max(len(c), *(len(row[i]) for row in rows)) for i, c in enumerate(cols)]
    fmt = "  ".join(f"{{:<{w}}}" for w in widths)
    print(fmt.format(*cols))
    print("  ".join("-" * w for w in widths))
    for row in rows:
        print(fmt.format(*row))

    counts: dict[str, int] = {}
    for r in results:
        counts[r.status] = counts.get(r.status, 0) + 1
    summary = ", ".join(f"{k}={v}" for k, v in sorted(counts.items()))
    print(f"\nCompleted {len(results)} probes in {total_ms / 1000.0:.1f}s ({summary})")


def main() -> int:
    parser = argparse.ArgumentParser(description="Live Aliflix streaming provider health probe")
    parser.add_argument("--quick", action="store_true", help="Run a smaller 4-title fast matrix")
    parser.add_argument("--timeout", type=float, default=10.0, help="Per-request timeout in seconds")
    parser.add_argument("--workers", type=int, default=12, help="Concurrent worker count")
    parser.add_argument("--output", type=str, default=".local/provider-probe-latest.json", help="JSON report output path")
    parser.add_argument("--strict", action="store_true", help="Exit non-zero if any provider has 0 OK results")
    args = parser.parse_args()

    titles = QUICK_TITLES if args.quick else DEFAULT_TITLES
    jobs = build_jobs(titles, args.timeout)
    t0 = time.monotonic()
    results: list[ProbeResult] = []
    with concurrent.futures.ThreadPoolExecutor(max_workers=args.workers) as pool:
        futs = [pool.submit(fn) for _, fn in jobs]
        for fut in concurrent.futures.as_completed(futs):
            results.append(fut.result())
    results.sort(key=lambda r: (r.provider, r.title))
    total_ms = int((time.monotonic() - t0) * 1000)

    print_report(results, total_ms)

    if args.output:
        out_path = Path(args.output)
        out_path.parent.mkdir(parents=True, exist_ok=True)
        payload = {
            "timestamp": time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime()),
            "total_ms": total_ms,
            "results": [dataclasses.asdict(r) for r in results],
        }
        out_path.write_text(json.dumps(payload, indent=2), encoding="utf-8")
        print(f"Report written to {out_path}")

    if args.strict:
        by_provider: dict[str, list[ProbeResult]] = {}
        for r in results:
            by_provider.setdefault(r.provider, []).append(r)
        dead = [p for p, items in by_provider.items() if not any(x.status in ("OK", "GATED") for x in items)]
        if dead:
            print(f"STRICT FAILURE: providers with zero healthy responses: {', '.join(sorted(dead))}", file=sys.stderr)
            return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
