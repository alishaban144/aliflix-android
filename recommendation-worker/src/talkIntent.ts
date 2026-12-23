import type { RecommendationResult } from './types';
import { discoveryConstraints, extractExactYearConstraint } from './discoveryConstraints';
import { RecommendationFiltersSchema } from './schemas';

/** Only complete, mechanically checkable catalogue refinements may reuse a
 * researched collection. A new premise, anchor or request for additional
 * choices still needs research; retained results never pretend to be exhaustive. */
export function refineTalkCollection(results:RecommendationResult[],question:string):RecommendationResult[]|null {
 const q=question.toLowerCase().replace(/\.\s*(?:keep|preserve|retain)\s+(?:all\s+)?(?:the\s+)?(?:other|remaining|same)\s+constraints(?:\s+(?:from|of)\s+(?:this|the|that|previous)\s+search)?[.!?\s]*$/,'').trim().replace(/[.!?]+$/,'');
 const prefix='(?:(?:only|just|show(?: me)?|give(?: me)?)\\s+)?';
 const media='(?:(?:films?|movies?|titles?|series|shows?)\\s+)?';
 const date='(?:(?:from|since|after|before|until|through|in|of)\\s+(?:18|19|20)\\d{2}(?:\\s+(?:onwards?|and later|and newer))?|(?:from\\s+|in\\s+|of\\s+)?(?:this|last|current)\\s+year|(?:more\\s+)?(?:recent|newer|latest))';
 const runtime='(?:under|less than|at most)\\s+\\d{1,3}\\s+(?:minutes?|mins?)';
 const status='(?:ended|finished|completed|running|ongoing|returning)\\s+(?:series|shows?)';
 if(!new RegExp('^'+prefix+'(?:'+media+'(?:'+date+'|'+runtime+')|'+status+')$','i').test(q))return null;
 const filters=discoveryConstraints(RecommendationFiltersSchema.parse({}),q);
 const seriesStatus=talkSeriesStatus(q);
 const kept=results.filter(value=>{
  const year=Number(value.releaseDate?.slice(0,4));
  if((filters.minimumYear||filters.maximumYear)&&!Number.isInteger(year))return false;
  if(filters.minimumYear&&year<filters.minimumYear||filters.maximumYear&&year>filters.maximumYear)return false;
  if(filters.maximumRuntimeMinutes&&(value.runtimeMinutes==null||value.runtimeMinutes>filters.maximumRuntimeMinutes))return false;
  if(seriesStatus&&(value.mediaType!=='tv'||value.status?.toLowerCase()!==(seriesStatus==='ended'?'ended':'returning series')))return false;
  return true;
 });
 return kept.length?kept:null;
}

export function canRetainTalkResearch(failure:{status:number;code:string}|undefined):boolean {
 return !!failure&&([429,500,502,503,504].includes(failure.status)||(failure.status===422&&failure.code==='NO_RESEARCH'));
}
const TALK_NUMBER_WORDS: Record<string, number> = {
 one:1,two:2,three:3,four:4,five:5,six:6,seven:7,eight:8,nine:9,ten:10,eleven:11,twelve:12,dozen:12,
 thirteen:13,fourteen:14,fifteen:15,sixteen:16,twenty:20,
 eins:1,zwei:2,drei:3,vier:4,fünf:5,funf:5,sechs:6,sieben:7,acht:8,neun:9,zehn:10,elf:11,zwölf:12,zwolf:12,
 واحد:1,واحدة:1,واحده:1,اثنان:2,اثنين:2,ثلاث:3,ثلاثة:3,ثلاثه:3,أربع:4,اربع:4,أربعة:4,اربعه:4,
 خمس:5,خمسة:5,خمسه:5,ست:6,ستة:6,سته:6,سبع:7,سبعة:7,سبعه:7,ثمان:8,ثمانية:8,ثمانيه:8,تسع:9,تسعة:9,تسعه:9,عشر:10,عشرة:10,عشره:10,
};

function parseExplicitQuantity(question: string): number | undefined {
 const normalized = question
  .replace(/[٠-٩]/g, c => String(c.charCodeAt(0) - 0x660))
  .replace(/[۰-۹]/g, c => String(c.charCodeAt(0) - 0x6f0))
  .replace(/\b(?:18|19|20)\d{2}s?\b/g, ' ')
  .replace(/\b(?:last|past)\s+(?:\d+|one|two|three|four|five|six|seven|eight|nine|ten)\s+years?\b/gi, ' ')
  .replace(/\b(?:season|staffel|episode|folge|part|chapter)\s+\d+\b/gi, ' ')
  .replace(/\b\d+\s*(?:minutes?|mins?|minuten|hours?|hrs?|h)\b/gi, ' ');
 if (/\b(?:a\s+)?dozen\b/i.test(normalized)) return 12;
 if (/\b(?:a\s+couple\s+of|couple\s+of)\b/i.test(normalized)) return 2;
 if (/\b(?:فيلمين|مسلسلين)\b/u.test(normalized)) return 2;
 if (/\b(?:just|only)\s+(?:one|1|ein(?:en|e)?)\b/i.test(normalized) || /\bnur\s+(?:ein(?:en|e|s)?|1)\b/i.test(normalized)) return 1;
 const wordKeys = Object.keys(TALK_NUMBER_WORDS).join('|');
 const mediaNouns = '(?:titles?|movies?|films?|series|shows?|choices?|recommendations?|picks?|ones?|options?|thrillers?|comed(?:y|ies)|dramas?|horrors?|documentaries|anime|filme|serien|أفلام|افلام|فيلم|مسلسلات|مسلسل|خيارات|ترشيحات)';
 const beforeNoun = new RegExp(`(?:^|[^\\p{L}\\p{N}])(${wordKeys}|[1-9]\\d?)\\+?\\s+(?:[\\p{L}-]+\\s+){0,4}${mediaNouns}(?=$|[^\\p{L}\\p{N}])`, 'iu').exec(normalized)?.[1]?.toLowerCase();
 if (beforeNoun) {
  const value = TALK_NUMBER_WORDS[beforeNoun] ?? Number(beforeNoun);
  if (Number.isFinite(value) && value >= 1) return value;
 }
 const bareAction = new RegExp(`\\b(?:give|show|suggest|recommend|find|pick|list|name|bring|send|make|want|need|gib|zeig|empfiehl|nenne)\\s+(?:me\\s+|us\\s+|mir\\s+|uns\\s+)?(${wordKeys}|[1-9]\\d?)(?=$|[\\s,.!?])`, 'iu').exec(normalized)?.[1]?.toLowerCase()
  || new RegExp(`(?:اعطني|أعطني|اقترح|رشح|هات)(?:\\s+لي)?\\s+(${wordKeys}|[1-9]\\d?)(?=$|[\\s,.!?،])`, 'iu').exec(normalized)?.[1]?.toLowerCase();
 if (bareAction) {
  const value = TALK_NUMBER_WORDS[bareAction] ?? Number(bareAction);
  if (Number.isFinite(value) && value >= 1) return value;
 }
 if (/\b(?:a bunch|lots of|plenty of|full list|long list|many)\b/i.test(normalized)) return 12;
 return undefined;
}

export function talkRecommendationCount(question:string,proposed?:number,defaultCount=8):number {
 const explicit = parseExplicitQuantity(question);
 if (explicit !== undefined) return Math.max(1, Math.min(16, explicit));
 return Math.max(1, Math.min(16, proposed ?? defaultCount));
}
/** Chat is a collection surface; open discovery defaults to twelve titles. */
export function talkChatRecommendationCount(question:string):number {
 const explicit = parseExplicitQuantity(question);
 return Math.max(1, Math.min(24, explicit ?? 12));
}
export function talkSeriesStatus(question:string):'ended'|'returning'|undefined {
 const segments=question.split('User refinement:');if(segments.length>1){for(const segment of segments.reverse()){const value=talkSeriesStatus(segment);if(value)return value}return undefined}
 if(/\b(?:not|no|exclude|without)\s+(?:any\s+)?(?:ended|finished|completed)\s+(?:series|shows?)\b/i.test(question))return 'returning';
 if(/\b(?:ended|finished|completed)\s+(?:series|shows?)\b|\b(?:series|shows?)\s+(?:that\s+)?(?:have\s+)?ended\b/i.test(question))return 'ended';
 if(/\b(?:running|ongoing|returning)\s+(?:series|shows?)\b/i.test(question))return 'returning';
 return undefined;
}
export function talkRecommendationQuery(question:string|undefined,toolQuery:string,previousQuery?:string,now=new Date()):string {
 const current=question?.trim();
 if(!current)return toolQuery;
 if(previousQuery&&/^(?:(?:can|could|would) you\s+)?(?:(?:give|show) me\s+|suggest\s+|recommend\s+)?(?:some\s+|any\s+)?(?:more|other|different|another)(?:\s+(?:more|other|different|new))?(?:\s+(?:ones?|titles?|choices?|movies?|films?|shows?|series|recommendations?))?(?:\s+please)?[.!?]*$/i.test(current))return previousQuery;
 // An explicit year request (e.g. "display again movies from 2026" or "movies from this year") replaces any stale prior era.
 if(extractExactYearConstraint(current, now.getUTCFullYear()) !== undefined) {
  return current.slice(-2000);
 }
 // The captured prior request owns inherited constraints. A model expansion
 // must not add an unrequested recent-only era to a relative mood refinement.
 return /\b(?:those|these|them|same ones|other ones|different ones|more like|more of|that kind|similar ones|less|still|lighter|darker|only|more recent|newer|ended series|running series|same constraints)\b/i.test(current)
  ? `${previousQuery||toolQuery}\nUser refinement: ${current}`.slice(-2000) : current;
}

/** Resolve era preference at the request boundary, rather than trusting model memory. */
export function talkRecommendationPolicy(query: string, now = new Date()) {
  const year = now.getUTCFullYear();
  const today = now.toISOString().slice(0, 10);
  const exactYear = extractExactYearConstraint(query, year);
  if (exactYear !== undefined && (exactYear >= year - 1 || /\b(?:this|last|current)\s+year\b/i.test(query))) {
    return {
      query: `${query}\nStrictly return ONLY real titles released in ${exactYear} (release date ${exactYear}-01-01 through ${exactYear === year ? today : `${exactYear}-12-31`}). NEVER substitute ${exactYear - 1}, ${exactYear - 2}, or ${exactYear - 3} titles.`,
      filters: { minimumYear: exactYear, maximumYear: exactYear },
    };
  }
  const eraRequested = /\b(?:classic|classics|older|old|retro|vintage|any (?:year|era)|all time|of all time|before|between|from (?:the )?(?:19|20)\d{2}|(?:19|20)\d0s|(?:19|20)\d{2}\s*(?:to|through|[-–])\s*(?:19|20)\d{2})\b|كلاسيك|قديم|جميع السنوات|älter|klassiker|vor \d{4}/i.test(query) || /^(?:19|20)\d{2}\b/.test(query.trim());
  const recentRequested=/\b(?:recent|latest|new|current|this year|last (?:three|3) years)\b|حديث|جديد|aktuell|neueste/i.test(query);
  return eraRequested||!recentRequested ? { query, filters: {} } : {
    query: `${query}\nRecommend released ${year - 3}–${year} titles first, as of ${today}. Use dated current sources. Exclude unreleased announcements. Do not substitute a decades-old classic.`,
    filters: { minimumYear: year - 3, maximumYear: year },
  };
}
/** Complex premises, named anchors and older eras still require research. */
export function simpleTalkDiscoveryGenres(query:string,now=new Date()):string[]|null {
 const year=now.getUTCFullYear();
 let rest=query.toLowerCase().replace(/[’']/g,' ').replace(/[-–]/g,' ')
  .replace(new RegExp(`\\b${year-3}\\s+(?:(?:to|through|and)\\s+)?${year}\\b`,'g'),' ')
  .replace(/\b(?:from|in|of|released\s+in)?\s*(?:this|last|current)\s+year\b/g,' ')
  .replace(/\b(?:from|in|of|released\s+in|out\s+in)\s+(?:18|19|20)\d{2}\b/g,' ')
  .replace(/\b(?:18|19|20)\d{2}\b/g,' ');
 const genres:string[]=[];
 const patterns:Array<[RegExp,string]>=[[/\b(?:science fiction|sci fi|scifi)\b/g,'Science Fiction'],[/\bhorror\b/g,'Horror'],[/\bthrillers?\b/g,'Thriller'],[/\bcomed(?:y|ies)\b/g,'Comedy'],[/\bdramas?\b/g,'Drama'],[/\baction\b/g,'Action'],[/\bcrime\b/g,'Crime'],[/\bromance\b/g,'Romance'],[/\bdocumentar(?:y|ies)\b/g,'Documentary']];
 for(const [pattern,genre] of patterns)rest=rest.replace(pattern,()=>{genres.push(genre);return ' ';});
 rest=rest.replace(/\b(?:i|we|what|should|would|like|you|can|could|please|instead|again|display|displayed|suggest|suggestions|recommend|recommendations|find|give|show|pick|list|me|us|a|an|the|some|one|two|three|four|five|six|seven|eight|nine|ten|eleven|twelve|[1-9][0-9]?|recent|latest|new|current|released|releases|release|year|years|out|movies?|films?|series|shows?|include|their|to|watch|for|from|in|of|between|with|today|now|tonight|something|best|good|top)\b/g,'').replace(/[\s,.!?;:+]/g,'');
 return rest||new Set(genres).size>1?null:genres;
}

export function cachedTalkDiscovery(query:string,collection:{results:RecommendationResult[];publishedAt:number},type:'movie'|'tv',excludedIds:Set<number>,excludedTitles:string[],now=new Date(),limit=3):RecommendationResult[] {
 const genres=simpleTalkDiscoveryGenres(query,now),year=now.getUTCFullYear();
 if(!genres||collection.publishedAt<now.getTime()-7*86400000||collection.publishedAt>now.getTime()+60000)return [];
 const exactYear=extractExactYearConstraint(query,year);
 const minDate=exactYear!==undefined?`${exactYear}-01-01`:`${year-3}-01-01`;
 const today=now.toISOString().slice(0,10);
 const maxDate=exactYear!==undefined&&exactYear<year?`${exactYear}-12-31`:today;
 const titleKey=(v:string)=>v.toLowerCase().replace(/[^\p{L}\p{N}]/gu,'');
 const excluded=new Set(excludedTitles.map(titleKey));
 const filtered=collection.results.filter(v=>v.mediaType===type&&!excludedIds.has(v.tmdbId)&&!excluded.has(titleKey(v.title))&&
  v.releaseDate&&v.releaseDate>=minDate&&v.releaseDate<=maxDate&&
  (v.finalScore>0||v.retrievalSources.length===1&&v.retrievalSources[0]===`https://www.themoviedb.org/${type}/${v.tmdbId}`)&&
  genres.every(g=>v.genres.includes(g))&&v.retrievalSources.length>0&&v.retrievalSources.every(source=>{try{const u=new URL(source);return u.protocol==='https:'&&!u.username&&!u.password;}catch{return false;}}))
  .sort((a,b)=>b.releaseDate!.localeCompare(a.releaseDate!)).slice(0,limit);
 if(exactYear===year&&filtered.length<Math.min(limit,3))return [];
 return filtered;
}
