import { isKnownWordPrefix, seedDynamicCatalogWords, type PrefixHint } from './popularCatalogIndex';

/**
 * Instant, typo-tolerant, multi-signal predictive search engine for Cloudflare Workers.
 * Combines:
 *   1. Sub-1 ms query normalization, curated acronym/alias expansion, prefix-safe SymSpell
 *      symmetric-delete dictionary lookup, and popular prefix index.
 *   2. Isolate-level warm title LRU seeded from /v3/home and previous TMDB results.
 *   3. Fast IMDb Suggestion API edge rescue (~60-150 ms) when high-authority complete-word hits are scarce.
 *   4. Authority-aware multi-signal ranking balancing text, prefix, token-fuzzy, phonetic,
 *      acronym, popularity, vote count, and rating — zero LLM latency in hot path.
 */

export interface ImdbSuggestion {
  id: string;
  label: string;
  kind: 'movie' | 'tv' | 'person' | 'other';
  year?: number;
  rank?: number;
}

const LEADING_ARTICLE_RE = /^(?:the|an|a|der|die|das|le|la|les|el|los|las|il|lo|gli)\s+/;

export function normalizeSearch(value: string): string {
  return value
    .normalize('NFKD')
    .replace(/\p{M}+/gu, '')
    .toLowerCase()
    .replace(/['’‘`]/g, '')
    .replace(/&/g, ' and ')
    .replace(/[^\p{L}\p{N}]+/gu, ' ')
    .replace(/\s+/g, ' ')
    .trim();
}

export function stripLeadingArticle(normalized: string): string {
  return normalized.replace(LEADING_ARTICLE_RE, '').trim();
}

export function baseTitle(normalized: string, raw: string): string {
  const beforeSep = raw.split(/\s*[:\-–—]\s*/, 1)[0] || raw;
  const cleaned = stripLeadingArticle(normalizeSearch(beforeSep));
  return cleaned || stripLeadingArticle(normalized);
}

export function compactKey(value: string): string {
  return normalizeSearch(value).replace(/\s+/g, '');
}

export function stemPlural(token: string): string {
  if (token.length <= 3) return token;
  if (token.endsWith('ies') && token.length > 4) return token.slice(0, -3) + 'y';
  if (token.endsWith('es') && token.length > 4 && /(ch|sh|x|z|s)es$/.test(token)) return token.slice(0, -2);
  if (token.endsWith('s') && !token.endsWith('ss')) return token.slice(0, -1);
  return token;
}

/** Lightweight Double-Metaphone-inspired sound-alike key for movie/name queries. */
export function phoneticKey(value: string): string {
  const s = compactKey(value);
  if (!s) return '';
  let key = s
    .replace(/knight/g, 'nite')
    .replace(/night/g, 'nite')
    .replace(/ph/g, 'f')
    .replace(/ck/g, 'k')
    .replace(/qu/g, 'kw')
    .replace(/sch/g, 'sk')
    .replace(/sh/g, 's')
    .replace(/ch/g, 'k')
    .replace(/gh/g, '')
    .replace(/wr/g, 'r')
    .replace(/kn/g, 'n')
    .replace(/dg/g, 'j')
    .replace(/c([eiy])/g, 's$1')
    .replace(/c/g, 'k')
    .replace(/z/g, 's')
    .replace(/y/g, 'i')
    .replace(/w/g, '');
  if (key.length > 1) {
    key = key[0] + key.slice(1).replace(/[aeiou]/g, '');
  }
  return key.replace(/(.)\1+/g, '$1');
}

export function acronymOf(raw: string): string {
  const words = normalizeSearch(raw).split(' ').filter(Boolean);
  if (words.length < 2) return '';
  const all = words.map(w => w[0]).join('');
  return all;
}

export function damerauLevenshtein(a: string, b: string): number {
  if (a === b) return 0;
  if (!a.length) return b.length;
  if (!b.length) return a.length;
  const maxLen = a.length + b.length;
  const d: number[][] = Array.from({ length: a.length + 2 }, () => new Array<number>(b.length + 2).fill(0));
  d[0][0] = maxLen;
  for (let i = 0; i <= a.length; i++) { d[i + 1][0] = maxLen; d[i + 1][1] = i; }
  for (let j = 0; j <= b.length; j++) { d[0][j + 1] = maxLen; d[1][j + 1] = j; }
  const da = new Map<string, number>();
  for (let i = 1; i <= a.length; i++) {
    let db = 0;
    for (let j = 1; j <= b.length; j++) {
      const i1 = da.get(b[j - 1]) ?? 0;
      const j1 = db;
      const cost = a[i - 1] === b[j - 1] ? 0 : 1;
      if (cost === 0) db = j;
      d[i + 1][j + 1] = Math.min(
        d[i][j] + cost,
        d[i + 1][j] + 1,
        d[i][j + 1] + 1,
        d[i1][j1] + (i - i1 - 1) + 1 + (j - j1 - 1),
      );
    }
    da.set(a[i - 1], i);
  }
  return d[a.length + 1][b.length + 1];
}

export function similarity(a: string, b: string): number {
  const na = normalizeSearch(a);
  const nb = normalizeSearch(b);
  if (!na || !nb) return 0;
  if (na === nb) return 1;
  return 1 - damerauLevenshtein(na, nb) / Math.max(na.length, nb.length);
}

/** High-value cinema/TV acronyms & common shorthand aliases. */
const CURATED_ALIASES: Record<string, string> = {
  lotr: 'the lord of the rings',
  got: 'game of thrones',
  hotd: 'house of the dragon',
  tlou: 'the last of us',
  himym: 'how i met your mother',
  tbbt: 'the big bang theory',
  b99: 'brooklyn nine nine',
  iasip: 'its always sunny in philadelphia',
  bb: 'breaking bad',
  bcs: 'better call saul',
  aot: 'attack on titan',
  snk: 'attack on titan',
  jjk: 'jujutsu kaisen',
  mha: 'my hero academia',
  opm: 'one punch man',
  fmab: 'fullmetal alchemist brotherhood',
  hxh: 'hunter x hunter',
  hp: 'harry potter',
  potc: 'pirates of the caribbean',
  tdk: 'the dark knight',
  tdkr: 'the dark knight rises',
  sw: 'star wars',
  mib: 'men in black',
  ff: 'fast and furious',
  f9: 'fast and furious',
  twd: 'the walking dead',
  atla: 'avatar the last airbender',
  lok: 'the legend of korra',
  mrrobot: 'mr robot',
  spiderman: 'spider man',
  spideman: 'spider man',
  ironman: 'iron man',
  batman: 'batman',
  superman: 'superman',
  antman: 'ant man',
  xmen: 'x men',
  wallE: 'wall e',
  walle: 'wall e',
  scifi: 'sci fi',
  interstllar: 'interstellar',
  interstelar: 'interstellar',
  artifise: 'artifice',
  shawshnk: 'shawshank',
};

/** Compact SymSpell symmetric-delete dictionary (built lazily on first lookup). */
const SYMSPELL_VOCAB: string[] = [
  'interstellar', 'inception', 'shining', 'shawshank', 'redemption', 'godfather', 'goodfellas',
  'breaking', 'better', 'prison', 'throne', 'thrones', 'knight', 'avatar', 'avengers', 'avenger',
  'potter', 'harry', 'philosopher', 'prisoner', 'azkaban', 'goblet', 'phoenix', 'hallows',
  'lord', 'rings', 'fellowship', 'towers', 'return', 'pirates', 'caribbean', 'stranger', 'things',
  'mother', 'father', 'friends', 'office', 'modern', 'family', 'criminal', 'minds', 'mentalist',
  'fantastic', 'beasts', 'first', 'steps', 'odyssey', 'ebenezer', 'bang', 'theory', 'young', 'sheldon',
  'dexter', 'sopranos', 'wire', 'chernobyl', 'succession', 'severance', 'silo', 'fallout',
  'witcher', 'mandalorian', 'andor', 'wars', 'trek', 'dune', 'blade', 'runner', 'matrix',
  'gladiator', 'titanic', 'parasite', 'whiplash', 'arrival', 'prestige', 'memento', 'oppenheimer',
  'barbie', 'joker', 'batman', 'superman', 'spider', 'wonder', 'woman', 'deadpool', 'wolverine',
  'guardians', 'galaxy', 'thanos', 'matrix', 'fight', 'club', 'pulp', 'fiction', 'reservoir',
  'schindler', 'list', 'inglourious', 'basterds', 'django', 'unchained', 'kill', 'bill',
  'forrest', 'gump', 'green', 'mile', 'saving', 'private', 'ryan', 'departed', 'wolf', 'wall',
  'street', 'shutters', 'island', 'catch', 'se7en', 'seven', 'zodiac', 'silence', 'lambs',
  'psycho', 'vertigo', 'alien', 'aliens', 'prometheus', 'terminator', 'jurassic', 'park',
  'world', 'back', 'future', 'indiana', 'jones', 'raiders', 'crusade', 'ghostbusters',
  'eternal', 'sunshine', 'spotless', 'mind', 'truman', 'show', 'artifice', 'girl', 'gone',
  'american', 'beauty', 'history', 'fargo', 'country', 'old', 'men', 'there', 'blood',
  'whiplash', 'moonlight', 'spotlight', 'birdman', 'revenant', 'mad', 'max', 'fury', 'road',
  'john', 'wick', 'matrix', 'jason', 'bourne', 'mission', 'impossible', 'james', 'bond',
  'skyfall', 'casino', 'royale', 'die', 'hard', 'lethal', 'weapon', 'heat', 'collateral',
  'drive', 'nightcrawler', 'prisoners', 'sicario', 'wind', 'river', 'hell', 'high', 'water',
  'hereditary', 'midsommar', 'lighthouse', 'witch', 'get', 'out', 'conjuring', 'insidious',
  'scream', 'halloween', 'exorcist', 'poltergeist', 'rosemary', 'baby', 'thing', 'fly',
  'spirited', 'away', 'mononoke', 'totoro', 'howl', 'moving', 'castle', 'akira', 'ghost',
  'shell', 'attack', 'titan', 'death', 'note', 'naruto', 'shippuden', 'piece', 'bleach',
  'dragon', 'fullmetal', 'alchemist', 'hunter', 'demon', 'slayer', 'jujutsu', 'kaisen',
  'chainsaw', 'frieren', 'solo', 'leveling', 'vinland', 'saga', 'berserk', 'cowboy', 'bebop',
  'shrek', 'toy', 'story', 'finding', 'nemo', 'dory', 'incredibles', 'ratatouille', 'monsters',
  'coco', 'inside', 'soul', 'up', 'wall', 'frozen', 'moana', 'zootopia', 'lion', 'king',
  'aladdin', 'beauty', 'beast', 'mulan', 'hercules', 'tarzan', 'tangled', 'spiderverse',
  'coraline', 'nightmare', 'before', 'christmas', 'kung', 'panda', 'train', 'how', 'your',
  'dragon', 'despicable', 'minions', 'christopher', 'nolan', 'quentin', 'tarantino',
  'martin', 'scorsese', 'steven', 'spielberg', 'denis', 'villeneuve', 'david', 'fincher',
  'stanley', 'kubrick', 'alfred', 'hitchcock', 'leonardo', 'dicaprio', 'brad', 'pitt',
  'keanu', 'reeves', 'tom', 'hanks', 'cruise', 'hardy', 'cillian', 'murphy', 'christian',
  'bale', 'ryan', 'gosling', 'reynolds', 'emma', 'stone', 'margot', 'robbie', 'scarlett',
  'johansson', 'florence', 'pugh', 'timothee', 'chalamet', 'zendaya', 'pedro', 'pascal',
  'bryan', 'cranston', 'aaron', 'paul', 'bob', 'odenkirk', 'matt', 'damon', 'ben', 'affleck',
  'robert', 'downey', 'deniro', 'al', 'pacino', 'morgan', 'freeman', 'sam', 'jackson',
  'house', 'westworld', 'lost', 'fringe', 'sherlock', 'peaky', 'blinders', 'vikings',
  'narcos', 'ozark', 'mindhunter', 'true', 'detective', 'fargo', 'black', 'mirror', 'dark',
  'money', 'heist', 'squid', 'alice', 'borderland', 'arcane', 'invincible', 'boys',
  'the', 'last', 'yellowjackets', 'ted', 'lasso', 'bear', 'white', 'lotus', 'euphoria',
  'fleabag', 'community', 'parks', 'recreation', 'brooklyn', 'nine', 'seinfeld', 'curb',
  'enthusiasm', 'always', 'sunny', 'philadelphia', 'arrested', 'development', 'archer',
  'rick', 'morty', 'bojack', 'horseman', 'simpsons', 'south', 'futurama', 'adventure',
  'time', 'gravity', 'falls', 'regular', 'star', 'gumball', 'sponge', 'bob', 'met',
];

const SYMSPELL_MAX_DIST = 2;
let deleteIndex: Map<string, string[]> | null = null;
let vocabSet: Set<string> | null = null;
let phoneticIndex: Map<string, string[]> | null = null;

function ensureSymSpell(): { deletes: Map<string, string[]>; vocab: Set<string>; phonetics: Map<string, string[]> } {
  if (deleteIndex && vocabSet && phoneticIndex) {
    return { deletes: deleteIndex, vocab: vocabSet, phonetics: phoneticIndex };
  }
  const deletes = new Map<string, string[]>();
  const vocab = new Set<string>();
  const phonetics = new Map<string, string[]>();
  const addDelete = (del: string, word: string) => {
    const existing = deletes.get(del);
    if (!existing) deletes.set(del, [word]);
    else if (existing.length < 6 && !existing.includes(word)) existing.push(word);
  };
  for (const rawWord of SYMSPELL_VOCAB) {
    const word = normalizeSearch(rawWord);
    if (!word || vocab.has(word)) continue;
    vocab.add(word);
    const pk = phoneticKey(word);
    if (pk.length >= 3) {
      const pList = phonetics.get(pk);
      if (!pList) phonetics.set(pk, [word]);
      else if (pList.length < 4 && !pList.includes(word)) pList.push(word);
    }
    addDelete(word, word);
    const d1 = new Set<string>();
    for (let i = 0; i < word.length; i++) {
      const cut = word.slice(0, i) + word.slice(i + 1);
      if (cut.length >= 2) {
        d1.add(cut);
        addDelete(cut, word);
      }
    }
    if (word.length >= 5) {
      for (const s of d1) {
        for (let i = 0; i < s.length; i++) {
          const cut2 = s.slice(0, i) + s.slice(i + 1);
          if (cut2.length >= 3) addDelete(cut2, word);
        }
      }
    }
  }
  deleteIndex = deletes;
  vocabSet = vocab;
  phoneticIndex = phonetics;
  return { deletes, vocab, phonetics };
}

const TOKEN_HOMOPHONES: Record<string, string> = {
  nite: 'knight',
  tonite: 'tonight',
  fite: 'fight',
  lite: 'light',
  rite: 'right',
  fone: 'phone',
  grl: 'girl',
  yur: 'your',
  muther: 'mother',
  breeking: 'breaking',
  badd: 'bad',
};

function symSpellToken(token: string): string | null {
  if (token.length < 3 || /^\d+$/.test(token)) return null;
  if (TOKEN_HOMOPHONES[token]) return TOKEN_HOMOPHONES[token];
  if (token.length < 4) return null;
  // Never "correct" a valid prefix of a known movie/TV word (e.g. "eben" -> "ben", "fant" -> ...).
  if (isKnownWordPrefix(token)) return null;
  const { deletes, vocab, phonetics } = ensureSymSpell();
  if (vocab.has(token)) return null;
  for (const w of vocab) {
    if (w.length > token.length && w.startsWith(token)) return null;
  }

  const maxDist = token.length >= 6 ? SYMSPELL_MAX_DIST : 1;
  const candidates = new Set<string>();
  const probe = (key: string) => {
    const hits = deletes.get(key);
    if (hits) for (const h of hits) candidates.add(h);
  };
  probe(token);
  const d1: string[] = [];
  for (let i = 0; i < token.length; i++) {
    const cut = token.slice(0, i) + token.slice(i + 1);
    if (cut.length >= 2) {
      d1.push(cut);
      probe(cut);
    }
  }
  if (maxDist >= 2) {
    for (const s of d1) {
      for (let i = 0; i < s.length; i++) {
        const cut2 = s.slice(0, i) + s.slice(i + 1);
        if (cut2.length >= 3) probe(cut2);
      }
    }
  }
  const pk = phoneticKey(token);
  if (pk.length >= 3) {
    const ph = phonetics.get(pk);
    if (ph) for (const w of ph) candidates.add(w);
  }

  let best: string | null = null;
  let bestDist = maxDist + 1;
  let bestScore = -1;
  for (const cand of candidates) {
    if (Math.abs(cand.length - token.length) > maxDist) continue;
    const dist = damerauLevenshtein(token, cand);
    const phoneticMatch = pk.length >= 3 && phoneticKey(cand) === pk;
    if (dist > maxDist && !(phoneticMatch && dist <= 3 && token.length >= 5)) continue;
    const sim = 1 - dist / Math.max(token.length, cand.length);
    if (sim < 0.58) continue;
    const score = sim + (token[0] === cand[0] ? 0.08 : 0) + (phoneticMatch ? 0.06 : 0);
    if (dist < bestDist || (dist === bestDist && score > bestScore)) {
      best = cand;
      bestDist = dist;
      bestScore = score;
    }
  }
  return best;
}

/** Isolate-level warm title cache seeded by /v3/home and previous search results. */
const MAX_WARM_TITLES = 600;
const warmTitles = new Map<string, { title: string; normalized: string; stripped: string; compact: string; popularity: number }>();

export function seedWarmTitles(entries: Array<{ title?: string | null; originalTitle?: string | null; popularity?: number }>): void {
  const dynamicTitles: string[] = [];
  for (const entry of entries) {
    for (const raw of [entry.title, entry.originalTitle]) {
      if (!raw) continue;
      const title = raw.trim();
      if (title.length < 2 || title.length > 100) continue;
      dynamicTitles.push(title);
      const normalized = normalizeSearch(title);
      if (!normalized) continue;
      const pop = entry.popularity ?? 0;
      const existing = warmTitles.get(normalized);
      if (existing) {
        if (pop > existing.popularity) existing.popularity = pop;
        warmTitles.delete(normalized);
        warmTitles.set(normalized, existing);
        continue;
      }
      if (warmTitles.size >= MAX_WARM_TITLES) {
        const first = warmTitles.keys().next().value;
        if (first !== undefined) warmTitles.delete(first);
      }
      warmTitles.set(normalized, {
        title,
        normalized,
        stripped: stripLeadingArticle(normalized),
        compact: normalized.replace(/\s+/g, ''),
        popularity: pop,
      });
    }
  }
  if (dynamicTitles.length > 0) seedDynamicCatalogWords(dynamicTitles);
}

function warmTitleCorrection(normalizedQuery: string): string | null {
  if (normalizedQuery.length < 4 || warmTitles.size === 0) return null;
  const qCompact = normalizedQuery.replace(/\s+/g, '');
  const qStripped = stripLeadingArticle(normalizedQuery);
  let best: { title: string; score: number } | null = null;
  for (const entry of warmTitles.values()) {
    if (entry.normalized === normalizedQuery || entry.stripped === qStripped || entry.compact === qCompact) return null;
    if (entry.stripped.startsWith(qStripped)) continue;
    const maxLen = Math.max(qStripped.length, entry.stripped.length);
    if (Math.abs(qStripped.length - entry.stripped.length) > 3 && qStripped.length < entry.stripped.length) {
      // Allow prefix match with minor typo
      if (qStripped.length >= 6) {
        const prefix = entry.stripped.slice(0, qStripped.length);
        const d = damerauLevenshtein(qStripped, prefix);
        if (d <= 2 && d / qStripped.length <= 0.25) {
          const score = 1 - d / qStripped.length + Math.log10(Math.max(1, entry.popularity)) * 0.03;
          if (!best || score > best.score) best = { title: entry.title, score };
        }
      }
      continue;
    }
    if (Math.abs(qStripped.length - entry.stripped.length) > 3) continue;
    const dist = damerauLevenshtein(qStripped, entry.stripped);
    const budget = maxLen >= 10 ? 3 : maxLen >= 6 ? 2 : 1;
    if (dist > 0 && dist <= budget && dist / maxLen <= 0.34) {
      const score = 1 - dist / maxLen + Math.log10(Math.max(1, entry.popularity)) * 0.03;
      if (!best || score > best.score) best = { title: entry.title, score };
    }
  }
  return best?.title ?? null;
}

/**
 * Produces an immediate (<1 ms) alias/SymSpell/warm-title rewrite if the raw query
 * clearly contains a known acronym or spelling typo. Returns null when query looks clean.
 */
export function instantQueryRewrite(rawQuery: string): string | null {
  const normalized = normalizeSearch(rawQuery);
  if (!normalized || normalized.length < 2) return null;

  const compact = normalized.replace(/\s+/g, '');
  const alias = CURATED_ALIASES[normalized] ?? CURATED_ALIASES[compact];
  if (alias && alias !== normalized) return alias;

  const warm = warmTitleCorrection(normalized);
  if (warm) return warm;

  const tokens = normalized.split(' ').filter(Boolean);
  let changed = false;
  const fixed = tokens.map(token => {
    const tokenAlias = CURATED_ALIASES[token];
    if (tokenAlias) {
      changed = true;
      return tokenAlias;
    }
    const corr = symSpellToken(token);
    if (corr && corr !== token) {
      changed = true;
      return corr;
    }
    return token;
  });
  if (!changed) return null;
  const candidate = fixed.join(' ').replace(/\s+/g, ' ').trim();
  return candidate && candidate !== normalized ? candidate : null;
}

/**
 * Fast IMDb Suggestion API edge lookup (~60-150 ms, CDN-cached).
 * Tolerates heavy typos across movies, TV series, AND actors/directors.
 */
export async function fetchImdbSuggestions(rawQuery: string, timeoutMs = 900): Promise<ImdbSuggestion[]> {
  const cleaned = normalizeSearch(rawQuery).slice(0, 80);
  if (cleaned.length < 2) return [];
  const encoded = encodeURIComponent(cleaned);
  const url = `https://v2.sg.media-imdb.com/suggestion/x/${encoded}.json`;
  const controller = new AbortController();
  const timer = setTimeout(() => controller.abort(), timeoutMs);
  try {
    const init: RequestInit & { cf?: Record<string, unknown> } = {
      headers: {
        accept: 'application/json',
        'user-agent': 'Mozilla/5.0 (compatible; Aliflix/3.1)',
      },
      signal: controller.signal,
      cf: { cacheTtlByStatus: { '200-299': 600, '400-599': 30 }, cacheEverything: true },
    };
    const response = await fetch(url, init);
    if (!response.ok) return [];
    const data = await response.json() as {
      d?: Array<{ id?: string; l?: string; qid?: string; y?: number; rank?: number }>;
    };
    if (!Array.isArray(data.d)) return [];
    const out: ImdbSuggestion[] = [];
    for (const row of data.d.slice(0, 12)) {
      if (!row?.id || !row?.l) continue;
      // Filter out IMDb promo links like "/best-of/", "/streaming", "in0000105".
      if (!/^(?:tt|nm)\d+$/.test(row.id)) continue;
      const qid = String(row.qid || '').toLowerCase();
      const kind: ImdbSuggestion['kind'] = row.id.startsWith('nm')
        ? 'person'
        : qid.includes('tv') || qid.includes('series') || qid.includes('episode') || qid.includes('mini')
          ? 'tv'
          : qid.includes('movie') || qid.includes('feature') || qid.includes('short') || row.id.startsWith('tt')
            ? 'movie'
            : 'other';
      out.push({
        id: row.id,
        label: row.l.trim(),
        kind,
        year: typeof row.y === 'number' ? row.y : undefined,
        rank: typeof row.rank === 'number' ? row.rank : undefined,
      });
      if (out.length >= 8) break;
    }
    return out;
  } catch {
    return [];
  } finally {
    clearTimeout(timer);
  }
}

/** Deterministic fallback query variants if IMDb suggestions fail or return empty. */
export function fallbackVariants(rawQuery: string): string[] {
  const normalized = stripLeadingArticle(normalizeSearch(rawQuery));
  if (!normalized) return [];
  const words = normalized.split(' ').filter(Boolean);
  const variants: string[] = [];
  if (words.length >= 2) {
    const longest = [...words].sort((a, b) => b.length - a.length)[0];
    variants.push(words.slice(0, -1).join(' '));
    variants.push(words.slice(1).join(' '));
    if (longest && longest.length >= 5) variants.push(longest);
    const last = words[words.length - 1];
    if (last.length >= 5) variants.push([...words.slice(0, -1), last.slice(0, Math.max(3, last.length - 2))].join(' '));
  } else if (words[0] && words[0].length >= 5) {
    const w = words[0];
    variants.push(w.slice(0, Math.max(3, Math.floor(w.length * 0.65))));
    variants.push(w.slice(Math.max(1, Math.floor(w.length * 0.35))));
  }
  return [...new Set(variants)].filter(v => v.length >= 3 && v !== normalized).slice(0, 3);
}

export interface SearchTextScore {
  /** Normalized text relevance in [0, 1]. */
  textScore: number;
  /** Composite ranking score incorporating popularity & vote signals. */
  totalScore: number;
  /** True when the candidate clearly matches as exact/prefix/near-exact. */
  strongMatch: boolean;
}

function tokenMatchScore(qToken: string, cTokens: string[]): number {
  const qStem = stemPlural(qToken);
  const qPhon = phoneticKey(qToken);
  let best = 0;
  for (const c of cTokens) {
    if (c === qToken) return 1;
    const cStem = stemPlural(c);
    if (cStem === qStem) { best = Math.max(best, 0.96); continue; }
    if (c.startsWith(qToken) && qToken.length >= 2) {
      best = Math.max(best, 0.86 + 0.1 * (qToken.length / c.length));
      continue;
    }
    if (qToken.length >= 3 && c.length >= 3) {
      const dist = damerauLevenshtein(qToken, c);
      const maxLen = Math.max(qToken.length, c.length);
      const sim = 1 - dist / maxLen;
      if (dist <= 2 && sim >= 0.55) {
        best = Math.max(best, dist === 1 ? Math.max(0.84, sim * 0.96) : sim * 0.90);
        continue;
      }
      if (qToken.length >= 4 && c.length > qToken.length) {
        const prefixDist = damerauLevenshtein(qToken, c.slice(0, qToken.length));
        if (prefixDist <= 1) {
          best = Math.max(best, 0.84);
          continue;
        }
      }
      if (qPhon.length >= 3 && phoneticKey(c) === qPhon && dist <= 3) {
        best = Math.max(best, 0.78);
      }
    }
  }
  return best;
}

function singleFormRelevance(rawQuery: string, qNorm: string, qStripped: string, qCompact: string, rawTitle: string): number {
  if (!rawTitle) return 0;
  const tNorm = normalizeSearch(rawTitle);
  if (!tNorm) return 0;
  const tStripped = stripLeadingArticle(tNorm);
  const tCompact = tNorm.replace(/\s+/g, '');
  const tStrippedCompact = tStripped.replace(/\s+/g, '');
  const tBase = baseTitle(tNorm, rawTitle);

  if (qNorm === tNorm || qStripped === tStripped || qCompact === tCompact || qCompact === tStrippedCompact) {
    return 1.0;
  }
  if (qStripped.length >= 4 && stemPlural(qStripped) === stemPlural(tStripped)) {
    return 0.985;
  }
  if (qStripped === tBase && qStripped.length >= 2) {
    return 0.97;
  }
  const aliasTarget = CURATED_ALIASES[qNorm] ?? CURATED_ALIASES[qCompact];
  if (aliasTarget && (tStripped === stripLeadingArticle(aliasTarget) || tStripped.startsWith(stripLeadingArticle(aliasTarget)))) {
    return 0.96;
  }
  const acr = acronymOf(rawTitle);
  const acrStripped = acronymOf(tStripped);
  if (qCompact.length >= 2 && (qCompact === acr || qCompact === acrStripped)) {
    return 0.90;
  }
  if (tStripped.startsWith(qStripped) || tNorm.startsWith(qNorm)) {
    const coverage = Math.min(1, qStripped.length / Math.max(1, tStripped.length));
    return 0.91 + 0.07 * coverage;
  }
  if (tBase.startsWith(qStripped) && qStripped.length >= 3) {
    const coverage = Math.min(1, qStripped.length / Math.max(1, tBase.length));
    return 0.89 + 0.07 * coverage;
  }
  if (tStrippedCompact.startsWith(qCompact) && qCompact.length >= 3) {
    return 0.85;
  }
  if (qStripped.length >= 3 && (tStripped.includes(` ${qStripped}`) || tBase.includes(qStripped))) {
    const coverage = Math.min(1, qStripped.length / Math.max(1, tBase.length));
    return 0.78 + 0.08 * coverage;
  }

  // Whole-string fuzzy against full title, stripped title, and base title before subtitle.
  let best = 0;
  for (const form of [tStripped, tBase, tNorm]) {
    const dist = damerauLevenshtein(qStripped, form);
    const maxLen = Math.max(qStripped.length, form.length);
    if (maxLen > 0) best = Math.max(best, 1 - dist / maxLen);
    // Prefix-typo check for partial typing into long franchise titles ("harry pot", "lord of the rig").
    if (form.length > qStripped.length + 2 && qStripped.length >= 4) {
      const prefixDist = damerauLevenshtein(qStripped, form.slice(0, qStripped.length));
      best = Math.max(best, (1 - prefixDist / qStripped.length) * 0.9);
    }
  }
  const phonQ = phoneticKey(qStripped);
  if (phonQ.length >= 3 && (phoneticKey(tStripped) === phonQ || phoneticKey(tBase) === phonQ)) {
    best = Math.max(best, 0.84);
  }

  // Token-level fuzzy alignment handles multi-word typos & subtitle-heavy franchises
  // (e.g. "harry poter" vs "Harry Potter and the Philosopher's Stone").
  const qTokens = qStripped.split(' ').filter(Boolean);
  const tTokens = tStripped.split(' ').filter(Boolean);
  if (qTokens.length > 0 && tTokens.length > 0) {
    let sum = 0;
    let strongCount = 0;
    for (const qt of qTokens) {
      const s = tokenMatchScore(qt, tTokens);
      sum += s;
      if (s >= 0.7) strongCount++;
    }
    const mean = sum / qTokens.length;
    if (strongCount === qTokens.length) {
      // Penalize extra words only lightly so franchise subtitles rank cleanly.
      const extraPenalty = Math.min(0.05, Math.max(0, tTokens.length - qTokens.length) * 0.01);
      best = Math.max(best, Math.min(0.95, mean * 0.97 - extraPenalty));
    } else if (strongCount >= Math.max(1, qTokens.length - 1)) {
      best = Math.max(best, mean * 0.84);
    }
  }

  return Math.max(0, Math.min(1, best));
}

export function scoreSearchCandidate(
  rawQuery: string,
  title: string,
  originalTitle = '',
  popularity = 0,
  voteCount = 0,
  voteAverage = 0,
): SearchTextScore {
  const qNorm = normalizeSearch(rawQuery);
  if (!qNorm) return { textScore: 0, totalScore: 0, strongMatch: false };
  const qStripped = stripLeadingArticle(qNorm);
  const qCompact = qNorm.replace(/\s+/g, '');

  const primary = singleFormRelevance(rawQuery, qNorm, qStripped, qCompact, title);
  const orig = originalTitle && originalTitle !== title
    ? singleFormRelevance(rawQuery, qNorm, qStripped, qCompact, originalTitle)
    : 0;
  const textScore = Math.max(primary, orig);
  const popBoost = Math.log10(Math.max(1, popularity + 1)) * 34;
  const voteBoost = Math.log10(Math.max(1, voteCount + 1)) * 52;
  const ratingBoost = Math.min(10, Math.max(0, voteAverage)) * 2.5;
  // Prevent obscure 0-vote exact word collisions (e.g. "Fanta" 1972) from burying iconic prefix matches
  // ("The Fantastic 4: First Steps", "Fantastic Beasts"), while keeping new/upcoming hits with popularity >= 8.
  const lowAuthorityPenalty = textScore >= 0.85 && voteCount < 25 && popularity < 8 ? 170 : 0;
  const totalScore = textScore * 1_000 +
    (textScore >= 0.45 ? popBoost + voteBoost + ratingBoost : popBoost * 0.25) -
    lowAuthorityPenalty;
  return { textScore, totalScore, strongMatch: textScore >= 0.72 };
}

/** True when `lastToken` matches a complete word (or plural stem) inside `title`. */
export function lastTokenMatchesFullWord(rawQuery: string, title: string, originalTitle = ''): boolean {
  const qTokens = stripLeadingArticle(normalizeSearch(rawQuery)).split(' ').filter(Boolean);
  const last = qTokens[qTokens.length - 1];
  if (!last || last.length < 2) return false;
  const lastStem = stemPlural(last);
  for (const form of [title, originalTitle]) {
    if (!form) continue;
    const words = normalizeSearch(form).split(' ').filter(Boolean);
    if (words.some(w => w === last || stemPlural(w) === lastStem)) return true;
  }
  return false;
}

/** Build deduplicated Netflix-style predictive autocomplete suggestion pills. */
export function buildPredictiveSuggestions(
  rawQuery: string,
  rankedTitles: string[],
  prefixHints: PrefixHint[],
  imdbSuggestions: ImdbSuggestion[],
  limit = 6,
): string[] {
  const qNorm = normalizeSearch(rawQuery);
  const seen = new Set<string>();
  const out: string[] = [];
  const push = (raw: string | undefined) => {
    const clean = raw?.trim();
    if (!clean || clean.length < 2 || clean.length > 60) return;
    const key = stripLeadingArticle(normalizeSearch(clean));
    if (!key || key === stripLeadingArticle(qNorm) || seen.has(key)) return;
    seen.add(key);
    out.push(clean);
  };
  // Surface top ranked matches first, then curated prefix hints, then IMDb hits.
  for (const t of rankedTitles.slice(0, 4)) push(t);
  for (const h of prefixHints) { if (out.length >= limit) break; push(h.title); }
  for (const s of imdbSuggestions) { if (out.length >= limit) break; if (s.kind !== 'person') push(s.label); }
  for (const t of rankedTitles.slice(4)) { if (out.length >= limit) break; push(t); }
  return out.slice(0, limit);
}

/** Decide whether a human-facing "correctedQuery" label is helpful and non-redundant. */
export function pickCorrectedQuery(rawQuery: string, candidate: string | null | undefined): string | undefined {
  if (!candidate) return undefined;
  const qNorm = normalizeSearch(rawQuery);
  const cNorm = normalizeSearch(candidate);
  if (!qNorm || !cNorm || qNorm === cNorm) return undefined;
  const qStripped = stripLeadingArticle(qNorm);
  const cStripped = stripLeadingArticle(cNorm);
  if (qStripped === cStripped) return undefined;
  if (cStripped.startsWith(qStripped)) return undefined;
  // Do not treat valid partial prefix matches ("fant" -> "Fantastic Beasts") as spelling corrections.
  if (cStripped.split(' ').some(w => w.startsWith(qStripped))) return undefined;
  return candidate.trim().slice(0, 120);
}
