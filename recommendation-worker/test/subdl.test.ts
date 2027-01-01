import { afterEach, describe, expect, it, vi } from 'vitest';
import worker from '../src/index';
import { decodeSubdlDownloadToken, parseSubdlSearchDocument, searchSubdlSubtitles } from '../src/subdl';
import { editionBucket, searchMergedSubtitles } from '../src/subtitlesMerge';

const env: any = {
  SUBDL_API_KEY: 'private-subdl-key',
  TMDB_API_KEY: 'private-tmdb-key',
  RECOMMENDATION_RATE_LIMITER: { limit: async () => ({ success: true }) },
};

afterEach(() => vi.restoreAllMocks());

describe('SubDL subtitle proxy', () => {
  it('classifies HDTV.ReEnc-Max as HDTV rather than HBO Max stream', () => {
    expect(editionBucket({
      id: 'hdtv', languageCode: 'EN', languageName: 'English',
      releaseName: 'How.I.Met.Your.Mother.S01E02.720p.HDTV.ReEnc-Max-Eng',
      fileName: 'How.I.Met.Your.Mother.S01E02.720p.HDTV.ReEnc-Max-Eng.vtt',
      hearingImpaired: false, format: 'vtt', downloadToken: 'tok',
    })).toBe('HDTV');
    expect(editionBucket({
      id: 'amzn', languageCode: 'EN', languageName: 'English',
      releaseName: 'How.I.Met.Your.Mother.S01E02.AMZN.WEBRip.DDP5.1',
      fileName: 'How.I.Met.Your.Mother.S01E02.AMZN.WEBRip.DDP5.1.srt',
      hearingImpaired: false, format: 'srt', downloadToken: 'tok2',
    })).toBe('AMZN');
  });

  it('phone searches include language-specific episode results beyond the early foreign tracks', async () => {
    const seen: URL[] = [];
    vi.spyOn(globalThis, 'fetch').mockImplementation(async input => {
      const url = new URL(input instanceof Request ? input.url : String(input));
      seen.push(url);
      if (url.hostname === 'api.themoviedb.org') return Response.json({ imdb_id: 'tt0944947' });
      if (url.hostname === 'opensubtitles-v3.strem.io') return Response.json({ subtitles:
        Array.from({ length: 50 }, (_, i) => ({ url: `https://opensubtitles-v3.strem.io/file/${i}.srt`, lang: i === 49 ? 'eng' : 'ara', movieReleaseName: `release-${i}` })) });
      return Response.json({ status: true, results: [{ imdb_id: 'tt0944947', tmdb_id: 1399, type: 'tv' }],
        subtitles: url.searchParams.get('languages') === 'EN' ? [{ name: 'Game.of.Thrones.S01E01.WEB.srt',
          language: 'EN', season: 1, episode: 1, format: 'srt', url: '/subtitle/got-en' }] : [] });
    });
    const result = await searchSubdlSubtitles(env, new URL('https://worker.test/v3/subtitles?mode=phone&type=tv&tmdbId=1399&season=1&episode=1&language=EN'));
    expect(result.tracks.length).toBe(51);
    expect(result.tracks[0].languageCode).toBe('EN');
    expect(result.tracks.filter(track => track.languageName === 'English')).toHaveLength(2);
    expect(seen.filter(url => url.hostname === 'api.subdl.com' && url.searchParams.get('languages') === 'EN')).toHaveLength(2);
    expect(result.mediaKey).toBe('tv:1399:s1:e1');
  });

  it('forwards file fingerprint hints without claiming an unconfirmed hash match', async () => {
    vi.spyOn(globalThis, 'fetch').mockImplementation(async input => {
      const url = new URL(input instanceof Request ? input.url : String(input));
      if (url.hostname === 'api.themoviedb.org') return Response.json({ imdb_id: 'tt1375666' });
      if (url.hostname === 'opensubtitles-v3.strem.io') {
        expect(decodeURIComponent(url.pathname)).toContain('videoHash=0000000000020003&videoSize=131072&filename=Inception.mp4.json');
        return Response.json({ subtitles: [{ url: 'https://opensubtitles-v3.strem.io/file/one.srt', lang: 'eng' }] });
      }
      return Response.json({ status: true, results: [{ imdb_id: 'tt1375666' }], subtitles: [] });
    });
    const result = await searchSubdlSubtitles(env, new URL('https://worker.test/v3/subtitles?mode=phone&type=movie&tmdbId=27205&videoHash=0000000000020003&videoSize=131072&filename=Inception.mp4'));
    expect(result.tracks).toHaveLength(1);
    expect(result.tracks[0].hashMatched).toBeUndefined();
  });
  it('keeps TV-only parameters out of exact movie searches', async () => {
    const fetchMock = vi.spyOn(globalThis, 'fetch').mockImplementation(async (input, init) => {
      const url = new URL(input instanceof Request ? input.url : String(input));
      if (url.hostname === 'api.themoviedb.org') {
        expect(url.pathname).toBe('/3/movie/27205/external_ids');
        return new Response(JSON.stringify({ id: 27205, imdb_id: 'tt1375666' }));
      }
      if (url.hostname === 'opensubtitles-v3.strem.io') {
        expect(url.pathname).toBe('/subtitles/movie/tt1375666.json');
        return new Response(JSON.stringify({ subtitles: [] }), { headers: { 'content-type': 'application/json' } });
      }
      expect(url.origin + url.pathname).toBe('https://api.subdl.com/api/v2/subtitles/search');
      expect(url.searchParams.has('api_key')).toBe(false);
      expect(new Headers(init?.headers).get('authorization')).toBe('Bearer private-subdl-key');
      expect(url.searchParams.get('imdb_id')).toBe('tt1375666');
      expect(url.searchParams.has('tmdb_id')).toBe(false);
      expect(url.searchParams.get('type')).toBe('movie');
      expect(url.searchParams.get('unpack')).toBe('1');
      expect(url.searchParams.has('full_season')).toBe(false);
      expect(url.searchParams.has('season_number')).toBe(false);
      expect(url.searchParams.has('episode_number')).toBe(false);
      return new Response(JSON.stringify({
        status: true,
        results: [{ imdb_id: 'tt1375666', tmdb_id: 27205, type: 'movie', name: 'Inception' }],
        subtitles: [{
          name: 'Inception.2010.1080p.srt',
          release_name: 'Inception.2010.1080p',
          language: 'EN',
          format: 'srt',
          url: '/subtitle/inception/en',
        }],
      }), { headers: { 'content-type': 'application/json' } });
    });

    const response = await worker.fetch(new Request(
      'https://worker.test/v3/subtitles?type=movie&tmdbId=27205',
    ), env);
    const body: any = await response.json();

    expect(response.status).toBe(200);
    expect(fetchMock).toHaveBeenCalledTimes(3);
    expect(body.mediaKey).toBe('movie:27205');
    expect(body.tracks).toHaveLength(1);
    expect(body.tracks[0].fileName).toBe('Inception.2010.1080p.srt');
    expect(JSON.stringify(body)).not.toContain('private-subdl-key');
  });

  it('combines direct and season-pack files while retaining the exact TV episode', async () => {
    const fetchMock = vi.spyOn(globalThis, 'fetch').mockImplementation(async (input, init) => {
      const url = new URL(input instanceof Request ? input.url : String(input));
      if (url.hostname === 'api.themoviedb.org') {
        expect(url.pathname).toBe('/3/tv/1405/external_ids');
        return new Response(JSON.stringify({ id: 1405, imdb_id: 'tt0773262' }));
      }
      if (url.hostname === 'opensubtitles-v3.strem.io') {
        expect(url.pathname).toBe('/subtitles/series/tt0773262:1:8.json');
        return new Response(JSON.stringify({ subtitles: [] }), { headers: { 'content-type': 'application/json' } });
      }
      expect(url.origin + url.pathname).toBe('https://api.subdl.com/api/v2/subtitles/search');
      expect(url.searchParams.has('api_key')).toBe(false);
      expect(new Headers(init?.headers).get('authorization')).toBe('Bearer private-subdl-key');
      expect(url.searchParams.get('imdb_id')).toBe('tt0773262');
      expect(url.searchParams.has('tmdb_id')).toBe(false);
      expect(url.searchParams.get('type')).toBe('tv');
      expect(url.searchParams.get('season')).toBe('1');
      expect(url.searchParams.get('unpack')).toBe('1');
      const seasonPack = url.searchParams.get('full_season') === '1';
      if (seasonPack) {
        expect(url.searchParams.has('episode')).toBe(false);
        return new Response(JSON.stringify({
          status: true,
          results: [{ imdb_id: 'tt0773262', tmdb_id: 1405, type: 'tv', name: 'Dexter' }],
          subtitles: [{
            release_name: 'Dexter.S01.1080p',
            full_season: true,
            lang: 'english',
            unpack_files: [
              { name: 'Dexter.S01E07.srt', season: 1, episode: 7, url: '/subtitle/pack/e7' },
              { name: 'Dexter.S01E08.srt', season: 1, episode: 8, url: '/subtitle/pack/e8' },
            ],
          }],
        }), { headers: { 'content-type': 'application/json' } });
      }
      expect(url.searchParams.get('episode')).toBe('8');
      expect(url.searchParams.has('full_season')).toBe(false);
      return new Response(JSON.stringify({
        status: true,
        results: [{ imdb_id: 'tt0773262', tmdb_id: 1405, type: 'tv', name: 'Dexter' }],
        subtitles: [{
          name: 'Dexter.S01E08.direct.srt',
          season: 1,
          episode: 8,
          lang: 'english',
          url: '/subtitle/direct/e8',
        }],
      }), { headers: { 'content-type': 'application/json' } });
    });

    const response = await worker.fetch(new Request(
      'https://worker.test/v3/subtitles?type=tv&tmdbId=1405&season=1&episode=8',
    ), env);
    const body: any = await response.json();

    expect(response.status).toBe(200);
    expect(fetchMock).toHaveBeenCalledTimes(4);
    expect(body.mediaKey).toBe('tv:1405:s1:e8');
    expect(body.tracks).toHaveLength(2);
    expect(body.tracks.map((track: any) => track.fileName)).toEqual([
      'Dexter.S01E08.direct.srt',
      'Dexter.S01E08.srt',
    ]);
    expect(JSON.stringify(body)).not.toContain('private-subdl-key');
  });

  it('rejects a mismatched TMDB result and mismatched episodes', () => {
    expect(parseSubdlSearchDocument({
      status: true,
      results: [{ tmdb_id: 999, type: 'tv' }],
      subtitles: [{ season: 1, episode: 8, url: '/subtitle/a/b', lang: 'EN' }],
    }, 'tv', 1405, 1, 8)).toEqual([]);

    expect(parseSubdlSearchDocument({
      status: true,
      results: [{ tmdb_id: 1405, type: 'tv' }],
      subtitles: [{ season: 1, episode: 7, url: '/subtitle/a/b', lang: 'EN' }],
    }, 'tv', 1405, 1, 8)).toEqual([]);
  });

  it('rejects a mismatched IMDb identity even when SubDL reports the requested TMDB id', () => {
    expect(parseSubdlSearchDocument({
      status: true,
      results: [{ imdb_id: 'tt9999999', tmdb_id: 603, type: 'movie' }],
      subtitles: [{ url: '/subtitle/wrong/title', lang: 'EN' }],
    }, 'movie', 603, undefined, undefined, 'tt0133093')).toEqual([]);
  });

  it('supports season zero specials while retaining the exact episode', async () => {
    vi.spyOn(globalThis, 'fetch').mockImplementation(async input => {
      const url = new URL(input instanceof Request ? input.url : String(input));
      if (url.hostname === 'api.themoviedb.org') {
        return new Response(JSON.stringify({ id: 123, imdb_id: 'tt1234567' }));
      }
      expect(url.searchParams.get('season')).toBe('0');
      expect(url.searchParams.get('episode')).toBe('2');
      return new Response(JSON.stringify({
        status: true,
        results: [{ imdb_id: 'tt1234567', tmdb_id: 123, type: 'tv' }],
        subtitles: [{ season: 0, episode: 2, url: '/subtitle/special/e2', lang: 'EN' }],
      }));
    });

    const response = await worker.fetch(new Request(
      'https://worker.test/v3/subtitles?type=tv&tmdbId=123&season=0&episode=2',
    ), env);
    const body: any = await response.json();

    expect(response.status).toBe(200);
    expect(body.mediaKey).toBe('tv:123:s0:e2');
    expect(body.tracks).toHaveLength(1);
  });

  it('fails safely when TMDB cannot provide a verifiable IMDb identity', async () => {
    const fetchMock = vi.spyOn(globalThis, 'fetch').mockResolvedValue(
      new Response(JSON.stringify({ id: 27205, imdb_id: null })),
    );

    const response = await worker.fetch(new Request(
      'https://worker.test/v3/subtitles?type=movie&tmdbId=27205',
    ), env);

    expect(response.status).toBe(502);
    expect(fetchMock).toHaveBeenCalledTimes(1);
    expect(await response.json()).toEqual({
      error: {
        code: 'SUBTITLE_IDENTITY_UNAVAILABLE',
        message: 'Subtitles could not verify this title yet',
        retryable: true,
      },
    });
  });

  it('decodes only SubDL subtitle paths and streams downloads with server-side auth', async () => {
    const token = parseSubdlSearchDocument({
      status: true,
      results: [{ tmdb_id: 27205, type: 'movie' }],
      subtitles: [{ url: '/subtitle/3197651-3213944.zip', lang: 'EN' }],
    }, 'movie', 27205)[0].downloadToken;
    expect(decodeSubdlDownloadToken(token)?.href).toBe(
      'https://dl.subdl.com/subtitle/3197651-3213944.zip',
    );
    expect(decodeSubdlDownloadToken('aHR0cHM6Ly9ldmlsLmV4YW1wbGUv')).toBeNull();

    vi.spyOn(globalThis, 'fetch').mockImplementation(async (input, init) => {
      expect(String(input)).toBe('https://dl.subdl.com/subtitle/3197651-3213944.zip');
      expect(new Headers(init?.headers).get('x-api-key')).toBe('private-subdl-key');
      return new Response('subtitle bytes', { headers: { 'content-type': 'application/octet-stream' } });
    });
    const response = await worker.fetch(
      new Request(`https://worker.test/v3/subtitles/download/${token}`),
      env,
    );
    expect(response.status).toBe(200);
    expect(await response.text()).toBe('subtitle bytes');
  });

  it('fails safely when the SubDL secret has not been configured', async () => {
    const response = await worker.fetch(
      new Request('https://worker.test/v3/subtitles?type=movie&tmdbId=27205'),
      { ...env, SUBDL_API_KEY: undefined },
    );
    expect(response.status).toBe(503);
    expect(await response.json()).toEqual({
      error: {
        code: 'SUBDL_NOT_CONFIGURED',
        message: 'Subtitles are not configured yet',
        retryable: false,
      },
    });
  });

  it('falls back to SubDL anonymous download only when a free key is rejected', async () => {
    const token = parseSubdlSearchDocument({
      status: true,
      results: [{ tmdb_id: 27205, type: 'movie' }],
      subtitles: [{ url: '/subtitle/free-key.zip', lang: 'EN' }],
    }, 'movie', 27205)[0].downloadToken;
    const fetchMock = vi.spyOn(globalThis, 'fetch')
      .mockResolvedValueOnce(new Response('paid only', { status: 403 }))
      .mockResolvedValueOnce(new Response('free subtitle', { status: 200 }));

    const response = await worker.fetch(
      new Request(`https://worker.test/v3/subtitles/download/${token}`),
      env,
    );

    expect(response.status).toBe(200);
    expect(await response.text()).toBe('free subtitle');
    expect(fetchMock).toHaveBeenCalledTimes(2);
    expect(new Headers(fetchMock.mock.calls[0][1]?.headers).get('x-api-key')).toBe('private-subdl-key');
    expect(new Headers(fetchMock.mock.calls[1][1]?.headers).has('x-api-key')).toBe(false);
  });

  it('recovers an expired unpacked-file link through the authenticated v2 download endpoint', async () => {
    const token = parseSubdlSearchDocument({
      status: true,
      results: [{ tmdb_id: 86831, type: 'tv' }],
      subtitles: [{
        season: 1,
        episode: 4,
        url: '/subtitle/hxp9APhXjI/23HbdmvIFo',
        lang: 'EN',
      }],
    }, 'tv', 86831, 1, 4)[0].downloadToken;
    const fetchMock = vi.spyOn(globalThis, 'fetch')
      .mockResolvedValueOnce(new Response('expired', { status: 404 }))
      .mockResolvedValueOnce(new Response('1\n00:00:01,000 --> 00:00:02,000\nHello', { status: 200 }));

    const response = await worker.fetch(
      new Request(`https://worker.test/v3/subtitles/download/${token}`),
      env,
    );

    expect(response.status).toBe(200);
    expect(await response.text()).toContain('-->');
    expect(fetchMock).toHaveBeenCalledTimes(2);
    expect(String(fetchMock.mock.calls[1][0])).toBe(
      'https://api.subdl.com/api/v2/subtitles/hxp9APhXjI/download?format=file',
    );
    expect(new Headers(fetchMock.mock.calls[1][1]?.headers).get('authorization'))
      .toBe('Bearer private-subdl-key');
  });

  it('recovers the original archive when v2 cannot return the selected unpacked file directly', async () => {
    const token=parseSubdlSearchDocument({status:true,results:[{tmdb_id:286217,type:'movie'}],
      subtitles:[{url:'/subtitle/parent123/file456',lang:'EN',release_name:'Movie.EXTENDED',file_name:'Movie.EXTENDED.srt'}]},'movie',286217)[0].downloadToken;
    const archive=new Uint8Array([80,75,3,4,1,2,3,4]);
    const fetchMock=vi.spyOn(globalThis,'fetch')
      .mockResolvedValueOnce(new Response('expired',{status:404}))
      .mockResolvedValueOnce(Response.json({error:'not_a_single_file'},{status:409}))
      .mockResolvedValueOnce(new Response(archive,{headers:{'content-type':'application/zip'}}));
    const response=await worker.fetch(new Request(`https://worker.test/v3/subtitles/download/${token}`),env);
    expect(response.status).toBe(200);
    expect(new Uint8Array(await response.arrayBuffer())).toEqual(archive);
    expect(String(fetchMock.mock.calls[0][0])).toContain('/subtitle/parent123/file456');
    expect(String(fetchMock.mock.calls[2][0])).toBe('https://api.subdl.com/api/v2/subtitles/parent123/download?format=zip');
    expect(new Headers(fetchMock.mock.calls[2][1]?.headers).get('authorization')).toBe('Bearer private-subdl-key');
    expect(response.headers.get('content-type')).toBe('application/zip');
  });

  it('preserves provider capacity errors instead of treating them as an archive-selection failure', async () => {
    const token=parseSubdlSearchDocument({status:true,results:[{tmdb_id:286217,type:'movie'}],subtitles:[{url:'/subtitle/parent123/file456',lang:'EN'}]},'movie',286217)[0].downloadToken;
    const fetchMock=vi.spyOn(globalThis,'fetch').mockResolvedValueOnce(new Response('expired',{status:404}))
      .mockResolvedValueOnce(Response.json({error:'api_download_limit_exceeded'},{status:429}));
    const response=await worker.fetch(new Request(`https://worker.test/v3/subtitles/download/${token}`),env);
    expect(response.status).toBe(429);
    expect(await response.json()).toMatchObject({error:{code:'SUBDL_RATE_LIMITED',retryable:true}});
    expect(fetchMock).toHaveBeenCalledTimes(2);
  });

  it('streams OpenSubtitles download directly with UTF-8 subtitle content', async () => {
    const rawUrl = 'https://subs5.strem.io/en/download/subencoding-stremio-utf8/src-api/file/1618';
    const token = btoa(rawUrl).replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/g, '');
    const fetchMock = vi.spyOn(globalThis, 'fetch').mockImplementation(async input => {
      expect(String(input)).toBe(rawUrl);
      return new Response('1\n00:00:01,000 --> 00:00:02,000\nHello World', {
        headers: { 'content-type': 'application/x-subrip; charset=utf-8' },
      });
    });
    const response = await worker.fetch(
      new Request(`https://worker.test/v3/subtitles/download/${token}`),
      env,
    );
    expect(response.status).toBe(200);
    expect(await response.text()).toContain('Hello World');
    expect(fetchMock).toHaveBeenCalledTimes(1);
  });

  it('merges Wyzie, SubDL, and OpenSubtitles in parallel preserving diverse release editions', async () => {
    const mergedEnv = {
      ...env,
      WYZIE_API_KEY: 'private-wyzie-key',
      CURSOR_SIGNING_SECRET: 'test-cursor-secret-for-wyzie-aes',
      SUBTITLE_RATE_LIMITER: { limit: async () => ({ success: true }) },
    };
    vi.spyOn(globalThis, 'fetch').mockImplementation(async input => {
      const url = new URL(input instanceof Request ? input.url : String(input));
      if (url.hostname === 'api.themoviedb.org') return Response.json({ imdb_id: 'tt0460649' });
      if (url.hostname === 'sub.wyzie.io') {
        return Response.json([{
          id: 'w1',
          url: 'https://sub.wyzie.io/c/abc?tok=123',
          display: 'English',
          language: 'en',
          release: 'HIMYM.S02E11.HDTV.XviD-LOL',
          fileName: 'HIMYM.S02E11.HDTV.XviD-LOL.srt',
          format: 'srt',
          source: 'subsource',
        }]);
      }
      if (url.hostname === 'api.subdl.com') {
        return Response.json({
          status: true,
          results: [{ imdb_id: 'tt0460649', tmdb_id: 1100, type: 'tv' }],
          subtitles: [{
            name: 'How.I.Met.Your.Mother.S02E11.WEB-DL.srt',
            release_name: 'How.I.Met.Your.Mother.S02E11.WEB-DL',
            language: 'EN',
            season: 2,
            episode: 11,
            format: 'srt',
            url: '/subtitle/himym-webdl',
          }],
        });
      }
      if (url.hostname === 'opensubtitles-v3.strem.io') {
        return Response.json({
          subtitles: [{
            url: 'https://opensubtitles-v3.strem.io/file/himym-dvd.srt',
            lang: 'eng',
            movieReleaseName: 'HIMYM.S02E11.DVDRip.srt',
          }],
        });
      }
      return new Response('', { status: 404 });
    });

    const result = await searchMergedSubtitles(mergedEnv, new URL('https://worker.test/v3/subtitles?mode=phone&type=tv&tmdbId=1100&season=2&episode=11&language=EN'));
    expect(result.tracks.length).toBe(3);
    expect(result.tracks.map(t => t.releaseName).join(' ')).toContain('WEB-DL');
    expect(result.tracks.map(t => t.releaseName).join(' ')).toContain('HDTV');
    expect(result.tracks.map(t => t.releaseName).join(' ')).toContain('DVDRip');
  });

  it('survives one subtitle provider failing when merging Wyzie and SubDL', async () => {
    const mergedEnv = {
      ...env,
      WYZIE_API_KEY: 'private-wyzie-key',
      CURSOR_SIGNING_SECRET: 'test-cursor-secret-for-wyzie-aes',
    };
    vi.spyOn(globalThis, 'fetch').mockImplementation(async input => {
      const url = new URL(input instanceof Request ? input.url : String(input));
      if (url.hostname === 'api.themoviedb.org') return Response.json({ imdb_id: 'tt0460649' });
      if (url.hostname === 'sub.wyzie.io') return new Response('', { status: 503 });
      if (url.hostname === 'api.subdl.com') {
        return Response.json({
          status: true,
          results: [{ imdb_id: 'tt0460649', tmdb_id: 1100, type: 'tv' }],
          subtitles: [{
            name: 'HIMYM.S02E11.WEB-DL.srt',
            release_name: 'HIMYM.S02E11.WEB-DL',
            language: 'EN',
            season: 2,
            episode: 11,
            format: 'srt',
            url: '/subtitle/himym-webdl',
          }],
        });
      }
      return Response.json({ subtitles: [] });
    });

    const result = await searchMergedSubtitles(mergedEnv, new URL('https://worker.test/v3/subtitles?mode=phone&type=tv&tmdbId=1100&season=2&episode=11&language=EN'));
    expect(result.tracks).toHaveLength(1);
    expect(result.tracks[0].releaseName).toContain('WEB-DL');
  });

  it('does not collapse multiple OpenSubtitles tracks with generic labels and ranks filename matches first', async () => {
    const mergedEnv = {
      ...env,
      WYZIE_API_KEY: 'private-wyzie-key',
      CURSOR_SIGNING_SECRET: 'test-cursor-secret-for-wyzie-aes',
    };
    vi.spyOn(globalThis, 'fetch').mockImplementation(async input => {
      const url = new URL(input instanceof Request ? input.url : String(input));
      if (url.hostname === 'api.themoviedb.org') return Response.json({ imdb_id: 'tt1160419' });
      if (url.hostname === 'sub.wyzie.io') {
        return Response.json([
          { id: 'w-forced', url: 'https://sub.wyzie.io/c/forced?tok=1', language: 'en', display: 'English', release: 'Dune.2021.1080p.WEB-DL.FLUX.Forced', fileName: 'Dune.2021.1080p.WEB-DL.FLUX.Forced.srt', format: 'srt', source: 'subsource' },
          { id: 'w-flux', url: 'https://sub.wyzie.io/c/flux?tok=2', language: 'en', display: 'English', release: 'Dune.2021.1080p.WEB-DL.DDP5.1-FLUX', fileName: 'Dune.2021.1080p.WEB-DL.DDP5.1-FLUX.srt', format: 'srt', source: 'subsource' },
        ]);
      }
      if (url.hostname === 'api.subdl.com') return Response.json({ status: true, results: [], subtitles: [] });
      if (url.hostname === 'opensubtitles-v3.strem.io') {
        return Response.json({
          subtitles: [
            { id: '101', url: 'https://opensubtitles-v3.strem.io/file/101.srt', lang: 'eng' },
            { id: '102', url: 'https://opensubtitles-v3.strem.io/file/102.srt', lang: 'eng' },
          ],
        });
      }
      return new Response('', { status: 404 });
    });

    const result = await searchMergedSubtitles(
      mergedEnv,
      new URL('https://worker.test/v3/subtitles?mode=phone&type=movie&tmdbId=438631&language=EN&filename=Dune.2021.1080p.WEB-DL.DDP5.1-FLUX.mkv'),
    );
    expect(result.tracks.length).toBe(4);
    expect(result.tracks[0].releaseName).toContain('FLUX');
    expect(result.tracks[0].releaseName).not.toContain('Forced');
    expect(result.tracks[result.tracks.length - 1].releaseName).toContain('Forced');
  });
});
