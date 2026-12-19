import { randomUUID } from 'node:crypto';
import { readFile } from 'node:fs/promises';

const endpoint = (process.argv[2] || process.env.RECOMMENDATION_URL || 'https://aliflix-recommendations.equable-equipment.workers.dev').replace(/\/$/, '');
const versionId = process.argv[3] || process.env.RECOMMENDATION_VERSION_ID || '';
const cases = JSON.parse(await readFile(new URL('../test/fixtures/voice-fast-eval-cases.json', import.meta.url), 'utf8'));

const normalize = (value = '') => value.toLocaleLowerCase().replace(/[^\p{L}\p{N}]+/gu, ' ').trim();
const sleep = ms => new Promise(resolve => setTimeout(resolve, ms));

const identityRes = await fetch(`${endpoint}/v1/party/identity`, {
  method: 'POST',
  headers: { 'content-type': 'application/json' },
  body: '{}',
  signal: AbortSignal.timeout(15_000),
});
if (!identityRes.ok) {
  throw new Error(`Failed to mint identity token: HTTP ${identityRes.status}`);
}
const { token } = await identityRes.json();
if (!token) throw new Error('Missing identity token');

async function runOne(fixture, voiceFast) {
  const started = Date.now();
  const response = await fetch(`${endpoint}/v4/ask/recommendations`, {
    method: 'POST',
    headers: {
      'content-type': 'application/json',
      authorization: `Bearer ${token}`,
      ...(versionId ? { 'Cloudflare-Workers-Version-Overrides': `aliflix-recommendations="${versionId}"` } : {}),
    },
    body: JSON.stringify({
      requestId: randomUUID(),
      mode: fixture.mode,
      query: fixture.query,
      mediaType: fixture.mediaType,
      aiModel: 'gemini-4-live',
      voiceFast,
      ...(fixture.anchors ? { anchors: fixture.anchors } : {}),
      filters: fixture.filters || {},
      library: fixture.library || [],
      // Distinct pageSize prevents the second run of a pair from reading the first run's cache entry.
      pageSize: voiceFast ? 9 : 8,
    }),
    signal: AbortSignal.timeout(45_000),
  });
  const wallMs = Date.now() - started;
  const body = await response.json();
  if (!response.ok) {
    throw new Error(`HTTP ${response.status}: ${JSON.stringify(body).slice(0, 240)}`);
  }
  const results = (Array.isArray(body.results) ? body.results : []).slice(0, 8);
  const titles = results.map(row => row.title);
  const normTitles = new Set(titles.map(normalize));
  const expectedHits = (fixture.expected || []).filter(title => normTitles.has(normalize(title)));
  const leakedTitles = (fixture.forbiddenTitles || []).filter(title => normTitles.has(normalize(title)));
  const leakedIds = (fixture.forbiddenIds || []).filter(id => results.some(row => row.tmdbId === id));
  const metrics = body.metrics || {};
  const generated = Number(metrics.generated || results.length || 0);
  const verified = Number(metrics.verified || results.length || 0);
  const hitRate = generated > 0 ? Number((verified / generated).toFixed(3)) : 0;
  const minimumExpected = Number(fixture.minimumExpectedHits ?? 0);
  const minimumVerified = Number(fixture.minimumVerified ?? 4);
  const passed =
    results.length >= minimumVerified &&
    expectedHits.length >= minimumExpected &&
    leakedTitles.length === 0 &&
    leakedIds.length === 0;
  return {
    id: fixture.id,
    bucket: fixture.bucket,
    voiceFast,
    passed,
    model: metrics.generationModel || 'unknown',
    pipeline: metrics.pipeline || 'unknown',
    verified: results.length,
    generated,
    hitRate,
    expectedHits,
    expectedCount: (fixture.expected || []).length,
    leakedTitles,
    leakedIds,
    elapsedMs: metrics.elapsedMs ?? wallMs,
    firstResultsMs: metrics.firstResultsMs ?? wallMs,
    wallMs,
    titles,
  };
}

const rows = [];
for (const [idx, fixture] of cases.entries()) {
  for (const voiceFast of [false, true]) {
    try {
      const report = await runOne(fixture, voiceFast);
      rows.push(report);
      console.log(JSON.stringify(report));
    } catch (error) {
      const failed = {
        id: fixture.id,
        bucket: fixture.bucket,
        voiceFast,
        passed: false,
        error: error instanceof Error ? error.message : String(error),
      };
      rows.push(failed);
      console.log(JSON.stringify(failed));
    }
    await sleep(2_200);
  }
  if (idx < cases.length - 1) await sleep(2_200);
}

const summarize = voiceFast => {
  const subset = rows.filter(r => r.voiceFast === voiceFast && !r.error);
  const failed = rows.filter(r => r.voiceFast === voiceFast && !r.passed);
  const avg = values => values.length ? Math.round(values.reduce((a, b) => a + b, 0) / values.length) : 0;
  const hitAvg = subset.length ? Number((subset.reduce((a, r) => a + (r.hitRate || 0), 0) / subset.length).toFixed(3)) : 0;
  const totalLeaks = subset.reduce((a, r) => a + (r.leakedTitles?.length || 0) + (r.leakedIds?.length || 0), 0);
  const byModel = {};
  for (const r of subset) byModel[r.model] = (byModel[r.model] || 0) + 1;
  const animeSubset = subset.filter(r => r.bucket === 'anime-international');
  const animeExpectedHits = animeSubset.reduce((a, r) => a + (r.expectedHits?.length || 0), 0);
  return {
    mode: voiceFast ? 'voiceFast' : 'geminiOnly',
    total: rows.filter(r => r.voiceFast === voiceFast).length,
    passed: rows.filter(r => r.voiceFast === voiceFast && r.passed).length,
    failedIds: failed.map(r => r.id),
    avgElapsedMs: avg(subset.map(r => r.elapsedMs)),
    avgFirstResultsMs: avg(subset.map(r => r.firstResultsMs)),
    avgHitRate: hitAvg,
    totalLeaks,
    animeExpectedHits,
    models: byModel,
  };
};

const summary = {
  endpoint,
  geminiOnly: summarize(false),
  voiceFast: summarize(true),
};
console.log('SUMMARY ' + JSON.stringify(summary));

const anyFailed = rows.some(r => !r.passed);
const anyLeaks = summary.geminiOnly.totalLeaks > 0 || summary.voiceFast.totalLeaks > 0;
if (anyFailed || anyLeaks) {
  process.exitCode = 1;
}
