import { searchSubdlSubtitles, type SubtitleSearchResponse, type SubtitleTrackResponse } from './subdl';
import { searchWyzieSubtitles } from './wyzie';
import type { RecommendationEnv } from './types';

export function editionBucket(track: SubtitleTrackResponse): string {
  const hay = `${track.releaseName} ${track.fileName}`.toUpperCase();
  // Check broadcast HDTV cuts BEFORE streaming tags so groups like "HDTV.ReEnc-Max" never masquerade as HBO Max.
  if (/\b(HDTV|PDTV|DSR)\b/.test(hay)) return 'HDTV';
  if (/\b(AMZN|AMAZON)\b/.test(hay)) return 'AMZN';
  if (/\b(NF|NETFLIX)\b/.test(hay)) return 'NF';
  if (/\b(DSNP|DISNEY\+?)\b/.test(hay)) return 'DSNP';
  if (/\b(HMAX|HBOMAX|ATVP|HULU|PCOK|PMTP)\b/.test(hay)) return 'STREAM';
  if (/\bWEB[.\-_ ]?DL\b/.test(hay)) return 'WEBDL';
  if (/\bWEB[.\-_ ]?RIP\b/.test(hay)) return 'WEBRIP';
  if (/\b(BLURAY|BLU[.\-_ ]?RAY|BDRIP|BRRIP)\b/.test(hay)) return 'BLURAY';
  if (/\b(DVD|DVDRIP)\b/.test(hay)) return 'DVD';
  return 'OTHER';
}

const GENERIC_RELEASE_NAMES = new Set([
  '', 'subtitle', 'subtitles', 'opensubtitles track', 'wyzie subtitle', 'subdl subtitle',
]);

const FORCED_TRACK_REGEX = /(?:^|[ ._\-[\]()])(?:forced|foreign[ ._-]*parts?|signs[ ._-]*only|songs[ ._-]*only|cd[ ._-]?[12]|disc[ ._-]?[12])(?:$|[ ._\-[\]()])/i;

function normalizedReleaseKey(track: SubtitleTrackResponse): string {
  const lang = track.languageCode.toUpperCase().slice(0, 2);
  const cleanRel = track.releaseName
    .toLowerCase()
    .replace(/\.(srt|vtt|ass|ssa|zip)$/g, '')
    .replace(/[^a-z0-9]+/g, ' ')
    .trim();
  const cleanFile = track.fileName
    .toLowerCase()
    .replace(/\.(srt|vtt|ass|ssa|zip)$/g, '')
    .replace(/[^a-z0-9]+/g, ' ')
    .trim();
  if (GENERIC_RELEASE_NAMES.has(cleanRel) && (GENERIC_RELEASE_NAMES.has(cleanFile) || cleanFile === cleanRel)) {
    return `${lang}|id|${track.id}`;
  }
  return `${lang}|${track.hearingImpaired ? 'hi' : 'std'}|${cleanRel}|${cleanFile}`;
}

function filenameMatchBonus(track: SubtitleTrackResponse, filenameHint: string): number {
  if (!filenameHint) return 0;
  const label = `${track.releaseName} ${track.fileName}`;
  let bonus = 0;
  const hintGroup = /-([A-Za-z0-9]{2,20})$/.exec(filenameHint.replace(/\.[a-z0-9]{2,4}$/i, ''))?.[1]?.toLowerCase();
  const trackGroup = /-([A-Za-z0-9]{2,20})$/.exec(track.releaseName.replace(/\.[a-z0-9]{2,4}$/i, ''))?.[1]?.toLowerCase();
  if (hintGroup && trackGroup && hintGroup === trackGroup && !/^(dl|rip|x264|x265|hevc|1080p|720p|2160p)$/.test(hintGroup)) {
    bonus += 600;
  }
  const hintBucket = editionBucket({
    id: '', languageCode: '', languageName: '', releaseName: filenameHint, fileName: filenameHint,
    hearingImpaired: false, format: '', downloadToken: '',
  });
  const trackBucket = editionBucket(track);
  if (hintBucket !== 'OTHER' && trackBucket !== 'OTHER') {
    if (hintBucket === trackBucket) bonus += 240;
    else if (
      ['WEBDL', 'WEBRIP', 'AMZN', 'NF', 'DSNP', 'STREAM'].includes(hintBucket) &&
      ['WEBDL', 'WEBRIP', 'AMZN', 'NF', 'DSNP', 'STREAM'].includes(trackBucket)
    ) {
      bonus += 140;
    } else {
      bonus -= 80;
    }
  }
  const hintTokens = new Set(
    filenameHint.toLowerCase().split(/[^a-z0-9]+/).filter(t => t.length >= 3 && !/^(https?|com|mp4|mkv|m3u8|srt|vtt|web)$/.test(t)),
  );
  if (hintTokens.size > 0) {
    const matched = new Set(label.toLowerCase().split(/[^a-z0-9]+/).filter(t => hintTokens.has(t)));
    bonus += Math.min(matched.size * 35, 245);
  }
  return bonus;
}

function trackPriority(track: SubtitleTrackResponse, preferredLang: string, filenameHint = ''): number {
  const lang = track.languageCode.toUpperCase().slice(0, 2);
  let score = 0;
  if (track.hashMatched) score += 10_000;
  if (preferredLang && lang === preferredLang) score += 2_000;
  else if (lang === 'EN') score += 500;
  if (FORCED_TRACK_REGEX.test(`${track.releaseName} ${track.fileName}`)) score -= 1_500;
  if (!track.hearingImpaired) score += 120;
  score += filenameMatchBonus(track, filenameHint);
  const bucket = editionBucket(track);
  if (bucket === 'WEBDL' || bucket === 'AMZN' || bucket === 'NF' || bucket === 'DSNP' || bucket === 'STREAM') score += 60;
  else if (bucket === 'WEBRIP' || bucket === 'BLURAY') score += 45;
  else if (bucket === 'DVD') score += 30;
  else if (bucket === 'HDTV') score += 10;
  return score;
}

/**
 * Queries Wyzie AND SubDL + OpenSubtitles in parallel so every release cut
 * (WEB-DL, WEBRip, BluRay, DVD, HDTV) is available for Sync With Audio's
 * automatic alternate-edition switching, and a single provider outage never
 * empties results.
 */
export async function searchMergedSubtitles(env: RecommendationEnv, url: URL): Promise<SubtitleSearchResponse> {
  const hasWyzie = Boolean(env.WYZIE_API_KEY?.trim());
  const hasSubdl = Boolean(env.SUBDL_API_KEY?.trim());
  if (!hasWyzie) return searchSubdlSubtitles(env, url);

  const tasks: Array<Promise<SubtitleSearchResponse>> = [searchWyzieSubtitles(env, url)];
  if (hasSubdl) {
    tasks.push(searchSubdlSubtitles(env, url));
  } else {
    // Even without SUBDL_API_KEY, keep OpenSubtitles v3 reachable only if SubDL key exists;
    // searchSubdlSubtitles requires SUBDL_API_KEY so we only run it when configured.
  }

  const settled = await Promise.allSettled(tasks);
  const fulfilled = settled
    .filter((entry): entry is PromiseFulfilledResult<SubtitleSearchResponse> => entry.status === 'fulfilled')
    .map(entry => entry.value);

  if (fulfilled.length === 0) {
    const firstRejected = settled.find((entry): entry is PromiseRejectedResult => entry.status === 'rejected');
    throw firstRejected!.reason;
  }

  if (fulfilled.length === 1) return fulfilled[0];

  const preferredLang = (url.searchParams.get('language') || '').trim().toUpperCase().slice(0, 2);
  const filenameHint = (url.searchParams.get('filename') || '').trim().slice(0, 240);
  const mode = url.searchParams.get('mode');
  const expanded = mode === 'phone' || mode === 'tv';
  const maxTracks = expanded ? 240 : 80;
  const mediaKey = fulfilled[0].mediaKey;

  const seenIds = new Set<string>();
  const seenKeys = new Set<string>();
  const combined: SubtitleTrackResponse[] = [];
  for (const response of fulfilled) {
    for (const track of response.tracks) {
      if (seenIds.has(track.id)) continue;
      const relKey = normalizedReleaseKey(track);
      if (seenKeys.has(relKey)) continue;
      seenIds.add(track.id);
      seenKeys.add(relKey);
      combined.push(track);
    }
  }

  // Sort by quality/language/filename/edition score while ensuring diverse edition buckets surface early
  // so alternate-edition sync probing sees WEB-DL, BluRay, DVD, and HDTV candidates!
  const sorted = combined.sort((a, b) => trackPriority(b, preferredLang, filenameHint) - trackPriority(a, preferredLang, filenameHint));
  const diverseFirst: SubtitleTrackResponse[] = [];
  const remainder: SubtitleTrackResponse[] = [];
  const seenBuckets = new Set<string>();
  for (const track of sorted) {
    const bucketKey = `${track.languageCode.toUpperCase().slice(0, 2)}:${editionBucket(track)}:${track.hearingImpaired ? 'hi' : 'std'}`;
    if (!seenBuckets.has(bucketKey)) {
      seenBuckets.add(bucketKey);
      diverseFirst.push(track);
    } else {
      remainder.push(track);
    }
  }

  return {
    mediaKey,
    tracks: [...diverseFirst, ...remainder].slice(0, maxTracks),
  };
}
