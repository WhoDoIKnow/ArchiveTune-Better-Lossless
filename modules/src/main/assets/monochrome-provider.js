/*
 * Built-in Monochrome lossless provider for ArchiveTune.
 * Resolves tracks through the Monochrome proxy API and streams Hi-Res / lossless FLAC.
 */
const MONOCHROME_ORIGIN = 'https://monochrome.st';
const MONOCHROME_API_HOSTS = ['https://api.jukebox.work', 'https://apiv2.monochrome.st'];
const MONOCHROME_HOSTS = ['https://qqdl.site', 'https://wolf.qqdl.site'];
const MONOCHROME_USER_AGENT = 'Mozilla/5.0 (Linux; Android 15) AppleWebKit/537.36';
const MONOCHROME_HEADERS = {
    'Origin': MONOCHROME_ORIGIN,
    'Referer': MONOCHROME_ORIGIN,
    'User-Agent': MONOCHROME_USER_AGENT,
    'Accept': 'application/json, text/plain, */*',
};
const SEARCH_LIMIT = 20;
const SEARCH_CACHE_TTL_MS = 10 * 60 * 1000;
const STREAM_CACHE_TTL_MS = 4 * 60 * 1000;
const searchCache = new Map();
const searchPending = new Map();
const streamCache = new Map();
const PLAYBACK_QUERY = 'audioquality=HI_RES_LOSSLESS&playbackmode=STREAM&assetpresentation=FULL';
const URL_PRIORITY = ['flac', 'lossless', 'hi-res', 'hi_res', 'hires', '24bit', '24-bit', 'high'];

function pruneCache(cache, limit) {
    while (cache.size > limit) {
        const oldest = cache.keys().next();
        if (oldest.done) break;
        cache.delete(oldest.value);
    }
}

async function requestMonochromeSession(mode) {
    try {
        const bridge = globalThis.__moduleMonochromeSession;
        if (typeof bridge !== 'function') return '';
        const value = await bridge(String(mode));
        return typeof value === 'string' ? value : '';
    } catch (_) {
        return '';
    }
}

function warmMonochromeSession() {
    try {
        const bridge = globalThis.__moduleMonochromeSession;
        if (typeof bridge !== 'function') return;
        const pending = bridge('0');
        if (pending && typeof pending.catch === 'function') pending.catch(() => {});
    } catch (_) { /* native bridge unavailable */ }
}

async function fetchJsonFromApi(url) {
    const response = await fetch(url, { method: 'GET', headers: requestHeaders() });
    if (!response.ok) {
        const error = new Error('Monochrome request failed with HTTP ' + response.status);
        error.status = response.status;
        throw error;
    }
    const text = await response.text();
    const trimmed = String(text || '').trim();
    if (trimmed.length === 0 || trimmed.charAt(0) === '<') {
        throw new Error('Monochrome returned a non-JSON response');
    }
    try {
        return JSON.parse(trimmed);
    } catch (_) {
        throw new Error('Monochrome returned invalid JSON');
    }
}

function audioHeaders() {
    return requestHeaders({ 'Accept': '*/*' });
}

function requestHeaders(extra) {
    const headers = Object.assign({}, MONOCHROME_HEADERS);
    if (extra) Object.keys(extra).forEach((key) => { headers[key] = extra[key]; });
    return headers;
}

async function fetchJsonFromHosts(path) {
    let lastError = null;
    for (const host of MONOCHROME_HOSTS) {
        const url = host + path;
        try {
            const response = await fetch(url, { method: 'GET', headers: requestHeaders() });
            if (!response.ok) {
                lastError = new Error('Monochrome request failed with HTTP ' + response.status);
                continue;
            }
            const text = await response.text();
            const trimmed = String(text || '').trim();
            if (trimmed.length === 0 || trimmed.charAt(0) === '<') {
                lastError = new Error('Monochrome returned a non-JSON response');
                continue;
            }
            let parsed;
            try {
                parsed = JSON.parse(trimmed);
            } catch (_) {
                lastError = new Error('Monochrome returned invalid JSON');
                continue;
            }
            return { host, data: parsed };
        } catch (error) {
            lastError = error instanceof Error ? error : new Error(String(error));
        }
    }
    throw lastError || new Error('No Monochrome API host is reachable');
}

async function fetchJsonUrl(url, host) {
    try {
        const response = await fetch(url, { method: 'GET', headers: requestHeaders() });
        if (!response.ok) throw new Error('Monochrome manifest request failed with HTTP ' + response.status);
        const text = await response.text();
        const trimmed = String(text || '').trim();
        if (trimmed.length === 0) throw new Error('Empty Monochrome response');
        return JSON.parse(trimmed);
    } catch (error) {
        throw error instanceof Error ? error : new Error(String(error));
    }
}

async function fetchText(url) {
    const response = await fetch(url, { method: 'GET', headers: requestHeaders() });
    if (!response.ok) throw new Error('Monochrome manifest request failed with HTTP ' + response.status);
    return await response.text();
}

function asString(value) {
    if (value === null || value === undefined) return '';
    if (typeof value === 'string') return value;
    if (typeof value === 'number') return String(value);
    return '';
}

function cleanText(value) {
    return asString(value).trim();
}

function artistNames(value) {
    if (!value) return [];
    if (typeof value === 'string') return [value.trim()].filter(Boolean);
    if (Array.isArray(value)) {
        const names = [];
        value.forEach((item) => {
            if (typeof item === 'string') {
                if (item.trim()) names.push(item.trim());
            } else if (item && typeof item === 'object') {
                const name = cleanText(item.name || item.title || item.displayName || item.artistName);
                if (name) names.push(name);
            }
        });
        return names;
    }
    if (typeof value === 'object') {
        const name = cleanText(value.name || value.title || value.displayName || value.artistName);
        return name ? [name] : [];
    }
    return [];
}

function albumTitle(value) {
    if (!value) return null;
    if (typeof value === 'string') return value.trim() || null;
    if (typeof value === 'object') return cleanText(value.title || value.name || value.albumTitle) || null;
    return null;
}

function parseDurationMs(track) {
    const rawMs = track.durationMs !== undefined ? track.durationMs
        : track.duration_ms !== undefined ? track.duration_ms
        : track.durationInMillis !== undefined ? track.durationInMillis : undefined;
    if (rawMs !== undefined && rawMs !== null && rawMs !== '') {
        const value = Number(rawMs);
        if (Number.isFinite(value) && value > 0) return Math.round(value);
    }
    const raw = track.duration !== undefined ? track.duration : track.length;
    if (raw !== undefined && raw !== null && raw !== '') {
        const value = Number(raw);
        if (Number.isFinite(value) && value > 0) {
            return Math.round(value > 10000 ? value : value * 1000);
        }
    }
    return null;
}

function parseExplicit(track) {
    const value = track.explicit !== undefined ? track.explicit : track.isExplicit;
    if (typeof value === 'boolean') return value;
    if (typeof value === 'string') {
        const normalized = value.trim().toLowerCase();
        if (normalized === 'true' || normalized === 'explicit') return true;
        if (normalized === 'false' || normalized === 'clean' || normalized === 'none') return false;
    }
    if (typeof value === 'number') return value !== 0;
    return null;
}

function looksLikeTrack(value) {
    if (!value || typeof value !== 'object' || Array.isArray(value)) return false;
    const id = cleanText(value.id !== undefined ? value.id : value.trackId !== undefined ? value.trackId : value.track_id);
    const title = cleanText(value.title || value.name || value.trackTitle);
    return id.length > 0 && title.length > 0;
}

function findTracksInPayload(payload) {
    if (Array.isArray(payload)) {
        if (payload.length === 0) return [];
        if (payload.some(looksLikeTrack)) return payload;
        return null;
    }
    if (!payload || typeof payload !== 'object') return null;
    const preferred = ['tracks', 'items', 'results', 'data', 'trackList', 'songs'];
    for (const key of preferred) {
        if (!(key in payload)) continue;
        const value = payload[key];
        if (Array.isArray(value)) {
            if (value.length === 0) return [];
            if (value.some(looksLikeTrack)) return value;
        } else if (value && typeof value === 'object') {
            const nested = findTracksInPayload(value);
            if (nested !== null) return nested;
        }
    }
    // Bounded deep search for wrappers whose key we did not anticipate.
    const queue = [{ value: payload, depth: 0 }];
    const seen = new Set();
    let visited = 0;
    while (queue.length > 0 && visited < 400) {
        const entry = queue.shift();
        visited++;
        const value = entry.value;
        if (!value || typeof value !== 'object' || entry.depth > 5 || seen.has(value)) continue;
        seen.add(value);
        if (Array.isArray(value)) {
            if (value.some(looksLikeTrack)) {
                const tracks = value.filter((item) => item && typeof item === 'object');
                if (tracks.length > 0) return tracks;
            }
            continue;
        }
        Object.keys(value).forEach((key) => {
            const child = value[key];
            if (child && typeof child === 'object') queue.push({ value: child, depth: entry.depth + 1 });
        });
    }
    return null;
}

function normalizeTrack(track) {
    const id = cleanText(
        track.trackId !== undefined ? track.trackId
            : track.id !== undefined ? track.id
                : track.track_id !== undefined ? track.track_id : track.urn,
    );
    if (!id) return null;
    const title = cleanText(track.title || track.name || track.trackTitle);
    if (!title) return null;
    let artists = [];
    if (Array.isArray(track.artistNames) && track.artistNames.length > 0) {
        artists = artistNames(track.artistNames);
    }
    if (artists.length === 0) artists = artistNames(track.artists);
    if (artists.length === 0) artists = artistNames(track.artist !== undefined ? track.artist : track.performer);
    if (artists.length === 0 && track.artist && typeof track.artist === 'object') {
        artists = artistNames(track.artist.name);
    }
    if (artists.length === 0) artists = [''];
    const album = albumTitle(
        track.album !== undefined ? track.album
            : track.albumTitle !== undefined ? track.albumTitle
                : track.releaseTitle !== undefined ? track.releaseTitle
                    : track.release && typeof track.release === 'object' ? track.release.title : '',
    );
    const durationMs = parseDurationMs(track);
    const explicit = parseExplicit(track);
    const isrc = cleanText(track.isrc || track.isrcCode || (track.attributes ? track.attributes.isrc : '')) || null;
    const normalized = { id, title, artists, album, explicit, isrc };
    if (durationMs && durationMs > 0) normalized.durationMs = durationMs;
    return normalized;
}

function normalizeSearchResult(payload) {
    const rawTracks = findTracksInPayload(payload);
    if (rawTracks === null) return null;
    const unique = [];
    const seen = new Set();
    for (const item of rawTracks) {
        if (!item || typeof item !== 'object') continue;
        const normalized = normalizeTrack(item);
        if (!normalized || seen.has(normalized.id)) continue;
        seen.add(normalized.id);
        unique.push(normalized);
        if (unique.length >= SEARCH_LIMIT) break;
    }
    return { tracks: unique };
}

async function searchTracks(query, _limit) {
    const text = cleanText(query);
    if (!text) return { tracks: [] };
    const cacheKey = text.toLowerCase();
    const cached = searchCache.get(cacheKey);
    if (cached && cached.expires > Date.now()) return cached.value;
    const pending = searchPending.get(cacheKey);
    if (pending) return pending;
    // Start obtaining the playback session in the background while the user browses results.
    warmMonochromeSession();
    const task = (async () => {
        const paths = [
            '/catalog/search/tracks?q=' + encodeURIComponent(text) + '&limit=' + SEARCH_LIMIT,
            '/catalog/search?q=' + encodeURIComponent(text),
        ];
        let lastError = null;
        for (const host of MONOCHROME_API_HOSTS) {
            for (const path of paths) {
                try {
                    const data = await fetchJsonFromApi(host + path);
                    const normalized = normalizeSearchResult(data);
                    if (normalized !== null) return normalized;
                    lastError = new Error('Monochrome search response did not contain tracks');
                } catch (error) {
                    lastError = error;
                }
            }
        }
        throw lastError || new Error('Monochrome search failed');
    })();
    searchPending.set(cacheKey, task);
    try {
        const value = await task;
        searchCache.set(cacheKey, { value, expires: Date.now() + SEARCH_CACHE_TTL_MS });
        pruneCache(searchCache, 64);
        return value;
    } finally {
        searchPending.delete(cacheKey);
    }
}

function resolveUrl(value, base) {
    let text = cleanText(value);
    if (!text) return '';
    if (/^https?:\/\//i.test(text)) return text;
    if (text.startsWith('//')) return 'https:' + text;
    let baseText = cleanText(base);
    if (!baseText) baseText = MONOCHROME_ORIGIN;
    if (!/^https?:\/\//i.test(baseText)) baseText = 'https://' + baseText;
    const originMatch = baseText.match(/^(https?:\/\/[^\/]+)/i);
    const origin = originMatch ? originMatch[1] : MONOCHROME_ORIGIN;
    if (text.startsWith('/')) return origin + text;
    if (text.startsWith('?')) return baseText + text;
    const directory = baseText.replace(/[?#][\s\S]*$/, '').replace(/\/[^\/]*$/, '');
    return directory + '/' + text;
}

function decodeXmlEntities(value) {
    return String(value || '')
        .replace(/&amp;/gi, '&')
        .replace(/&lt;/gi, '<')
        .replace(/&gt;/gi, '>')
        .replace(/&quot;/gi, '"')
        .replace(/&apos;/gi, "'");
}

function decodeBase64Manifest(value) {
    let text = String(value || '').trim();
    if (!text) return '';
    if (text.charAt(0) === '{' || text.charAt(0) === '[' || text.charAt(0) === '<' || /^https?:\/\//i.test(text)) return text;
    let normalized = text.replace(/\s+/g, '').replace(/-/g, '+').replace(/_/g, '/');
    if (normalized.length % 4 === 1) return text;
    while (normalized.length % 4 !== 0) normalized += '=';
    try {
        const binary = atob(normalized);
        try {
            return new TextDecoder().decode(Uint8Array.from(binary, (c) => c.charCodeAt(0)));
        } catch (_) {
            return binary;
        }
    } catch (_) {
        return text;
    }
}

function scoreUrl(url) {
    const lower = String(url || '').toLowerCase();
    const index = URL_PRIORITY.findIndex((keyword) => lower.includes(keyword));
    return index < 0 ? 999 : index;
}

function pickBestUrl(values) {
    const candidates = [];
    const visit = (value) => {
        if (!value) return;
        if (typeof value === 'string') {
            const text = value.trim();
            if (text) candidates.push(text);
        } else if (Array.isArray(value)) {
            value.forEach(visit);
        } else if (typeof value === 'object') {
            visit(value.url !== undefined ? value.url : value.uri !== undefined ? value.uri : value.href);
        }
    };
    visit(values);
    if (candidates.length === 0) return '';
    return candidates
        .map((value, index) => ({ value, index, score: scoreUrl(value) }))
        .sort((a, b) => a.score - b.score || a.index - b.index)[0].value;
}

function urlsFromObject(value) {
    if (!value || typeof value !== 'object') return [];
    if (Array.isArray(value.urls)) return value.urls;
    if (value.urls && typeof value.urls === 'object') {
        const urls = [];
        Object.keys(value.urls).forEach((key) => {
            const item = value.urls[key];
            if (typeof item === 'string') urls.push(item);
            else if (item && typeof item === 'object') urls.push(item.url || item.uri || item.href || '');
        });
        return urls.filter(Boolean);
    }
    if (Array.isArray(value)) {
        return value.map((item) => {
            if (typeof item === 'string') return item;
            if (item && typeof item === 'object') return item.url || item.uri || item.href || '';
            return '';
        }).filter(Boolean);
    }
    return [];
}

function parseAttributes(tag) {
    const attrs = {};
    const pattern = /([A-Za-z_:][-A-Za-z0-9_:.]*)\s*=\s*("([^"]*)"|'([^']*)')/g;
    let match;
    while ((match = pattern.exec(tag)) !== null) {
        attrs[match[1].toLowerCase()] = decodeXmlEntities(match[3] !== undefined ? match[3] : match[4]);
    }
    return attrs;
}

function parseRate(value) {
    if (value === undefined || value === null) return null;
    const matches = String(value).match(/\d+(?:\.\d+)?/g);
    if (!matches || matches.length === 0) return null;
    let best = 0;
    matches.forEach((item) => {
        const n = Number(item);
        if (Number.isFinite(n) && n > best) best = n;
    });
    if (best <= 0) return null;
    return best < 1000 ? Math.round(best * 1000) : Math.round(best);
}

function parseBits(value) {
    if (value === undefined || value === null) return null;
    const n = Number(String(value).match(/\d+/));
    if (!Number.isFinite(n) || n <= 0) return null;
    return n;
}

function analyzeMpd(mpdText, baseUrl, host, quality, fallbackTrackId) {
    const xml = String(mpdText || '');
    if (!xml || xml.indexOf('<MPD') < 0) return null;
    if (/<(?:\w+:)?ContentProtection\b/i.test(xml)) throw new Error('Protected DASH manifest');
    const mpdBaseUrls = [];
    const mpdOpen = xml.slice(0, xml.search(/<Period\b/i) >= 0 ? xml.search(/<Period\b/i) : xml.length);
    const basePattern = /<BaseURL\b[^>]*>([\s\S]*?)<\/BaseURL>/gi;
    let baseMatch;
    while ((baseMatch = basePattern.exec(mpdOpen)) !== null) {
        const value = decodeXmlEntities(baseMatch[1]).trim();
        if (value) mpdBaseUrls.push(value);
    }
    const representations = [];
    const repPattern = /<Representation\b([^>]*)>([\s\S]*?)<\/Representation>/gi;
    let repMatch;
    while ((repMatch = repPattern.exec(xml)) !== null) {
        const attrs = parseAttributes(repMatch[1]);
        const inner = repMatch[2];
        const innerBaseUrls = [];
        basePattern.lastIndex = 0;
        let innerMatch;
        while ((innerMatch = basePattern.exec(inner)) !== null) {
            const value = decodeXmlEntities(innerMatch[1]).trim();
            if (value) innerBaseUrls.push(value);
        }
        const hasSegments = /<Segment(?:Template|List|Base|Timeline)\b/i.test(inner);
        const baseList = innerBaseUrls.length > 0 ? innerBaseUrls : mpdBaseUrls;
        const direct = !hasSegments ? pickBestUrl(baseList) : '';
        const mime = attrs.mimetype || attrs['mime-type'] || attrs.type || '';
        const codecs = attrs.codecs || '';
        const bandwidth = Number(attrs.bandwidth || 0) || 0;
        const sampleRate = parseRate(attrs.audiosamplingrate || attrs.samplingrate || attrs.samplerate) || parseRate(direct);
        const bitDepth = parseBits(attrs.bitdepth || attrs.bitspersample || attrs['bit-depth']);
        const audio = /audio/i.test(mime) || /flac|pcm|mp4|opus/i.test(codecs) || /flac|\.m4a|\.mp4|\.ogg|\.opus/i.test(direct);
        representations.push({ attrs, direct, mime, codecs, bandwidth, sampleRate, bitDepth, audio, hasSegments });
    }
    // MPD-level BaseURL without any Representation elements (simple single-file manifest).
    if (representations.length === 0 && mpdBaseUrls.length > 0) {
        const direct = pickBestUrl(mpdBaseUrls);
        if (direct && !/\$(?:Number|Time|RepresentationID)\$/i.test(direct)) {
            return {
                url: resolveUrl(direct, baseUrl),
                mimeType: 'audio/flac',
                codecs: 'flac',
                sampleRate: parseRate(direct),
                bitDepth: null,
                variant: quality,
            };
        }
    }
    const sorted = representations.slice().sort((a, b) => {
        const aAudio = a.audio ? 1 : 0;
        const bAudio = b.audio ? 1 : 0;
        if (aAudio !== bAudio) return bAudio - aAudio;
        if ((a.sampleRate || 0) !== (b.sampleRate || 0)) return (b.sampleRate || 0) - (a.sampleRate || 0);
        return (b.bandwidth || 0) - (a.bandwidth || 0);
    });
    const best = sorted[0] || null;
    if (best && best.direct && !/\$(?:Number|Time|RepresentationID)\$/i.test(best.direct)) {
        return {
            url: resolveUrl(best.direct, baseUrl),
            mimeType: 'audio/flac',
            codecs: 'flac',
            sampleRate: best.sampleRate || null,
            bitDepth: best.bitDepth || null,
            variant: quality,
        };
    }
    const inline = xml.trim();
    if (inline.length > 900 * 1024) throw new Error('DASH manifest is too large');
    const fallbackUrl = resolveUrl(
        '/api/v1/tracks/' + encodeURIComponent(String(fallbackTrackId || '')) + '/manifest.mpd',
        host,
    );
    return {
        url: fallbackUrl,
        mimeType: 'application/dash+xml',
        codecs: best && best.codecs ? best.codecs : 'flac',
        sampleRate: best ? best.sampleRate : null,
        bitDepth: best ? best.bitDepth : null,
        variant: quality,
        inlineManifest: inline,
    };
}

function mergeMeta(result, extra) {
    if (!extra) return result;
    if (extra.sampleRate && !result.sampleRate) result.sampleRate = extra.sampleRate;
    if (extra.bitDepth && !result.bitDepth) result.bitDepth = extra.bitDepth;
    if (extra.codecs && !result.codecs) result.codecs = extra.codecs;
    if (extra.variant && !result.variant) result.variant = extra.variant;
    return result;
}

function extractHints(payload) {
    const hints = { sampleRate: null, bitDepth: null, codecs: '', variant: '' };
    const seen = new Set();
    const visit = (value, depth) => {
        if (!value || typeof value !== 'object' || depth > 6 || seen.has(value)) return;
        seen.add(value);
        if (Array.isArray(value)) {
            value.forEach((item) => visit(item, depth + 1));
            return;
        }
        if (!hints.sampleRate) hints.sampleRate = parseRate(value.sampleRate || value.audioSamplingRate || value.samplingRate);
        if (!hints.bitDepth) hints.bitDepth = parseBits(value.bitDepth || value.bitsPerSample || value.bit_depth);
        if (!hints.codecs) {
            const codec = cleanText(value.codecs || value.codec);
            if (codec) hints.codecs = codec;
        }
        if (!hints.variant) {
            const quality = cleanText(value.variant || value.audioQuality || value.quality || value.format);
            if (quality) hints.variant = quality;
        }
        Object.keys(value).forEach((key) => {
            const child = value[key];
            if (child && typeof child === 'object') visit(child, depth + 1);
        });
    };
    visit(payload, 0);
    return hints;
}

function extractPayloadCandidates(payload) {
    const result = {
        manifests: [],
        manifestUrls: [],
        directUrls: [],
        urlLists: [],
    };
    const seen = new Set();
    const pushUnique = (list, value) => {
        if (!value) return;
        if (typeof value === 'string' && value.trim()) {
            list.push(value.trim());
        } else if (typeof value === 'object') {
            list.push(value);
        }
    };
    const visit = (value, depth, key) => {
        if (value === null || value === undefined || depth > 7) return;
        if (typeof value === 'string') {
            if (key === 'manifest') pushUnique(result.manifests, value);
            else if (key === 'manifesturl' || key === 'manifest_url' || key === 'manifesturi') pushUnique(result.manifestUrls, value);
            else if (key === 'originaltrackurl' || key === 'original_track_url' || key === 'url' || key === 'streamurl' || key === 'stream_url' || key === 'playbackurl') pushUnique(result.directUrls, value);
            return;
        }
        if (Array.isArray(value)) {
            if (key === 'urls') {
                value.forEach((item) => pushUnique(result.urlLists, item));
            }
            value.forEach((item) => {
                if (typeof item === 'string') {
                    if (/^https?:\/\//i.test(item.trim())) pushUnique(result.urlLists, item.trim());
                } else if (item && typeof item === 'object') visit(item, depth + 1, key);
            });
            return;
        }
        if (typeof value !== 'object' || seen.has(value)) return;
        seen.add(value);
        Object.keys(value).forEach((childKey) => {
            const lower = childKey.toLowerCase();
            const child = value[childKey];
            if (lower === 'urls') {
                if (Array.isArray(child)) {
                    child.forEach((item) => pushUnique(result.urlLists, item));
                } else if (child && typeof child === 'object') {
                    Object.keys(child).forEach((k) => pushUnique(result.urlLists, child[k]));
                }
                return;
            }
            if (lower === 'manifest') {
                pushUnique(result.manifests, child);
                if (child && typeof child === 'object') {
                    const nestedUrls = urlsFromObject(child);
                    if (nestedUrls.length > 0) nestedUrls.forEach((u) => pushUnique(result.urlLists, u));
                }
                return;
            }
            if (lower === 'manifesturl' || lower === 'manifest_url' || lower === 'manifesturi') {
                pushUnique(result.manifestUrls, child);
                return;
            }
            if (lower === 'uri' && value === payload) {
                // Top-level uri is ambiguous; ignore unless it looks like a manifest URL.
                if (typeof child === 'string' && /\.mpd(?:\?|$)|manifest/i.test(child)) pushUnique(result.manifestUrls, child);
                return;
            }
            if (lower === 'attributes' && child && typeof child === 'object') {
                if (typeof child.uri === 'string' && child.uri.trim()) pushUnique(result.manifestUrls, child.uri.trim());
                if (typeof child.manifest === 'string') pushUnique(result.manifests, child.manifest);
                // attributes may still hold nested fields that we should inspect
                visit(child, depth + 1, lower);
                return;
            }
            if (lower === 'originaltrackurl' || lower === 'original_track_url' || lower === 'streamurl' || lower === 'stream_url' || lower === 'playbackurl') {
                pushUnique(result.directUrls, child);
                return;
            }
            if (lower === 'url' || lower === 'downloadurl' || lower === 'download_url') {
                if (typeof child === 'string') {
                    // A top-level/plain "url" value: manifest-looking URLs are fetched, others may play directly.
                    if (/\.mpd(?:\?|$)|manifest/i.test(child)) pushUnique(result.manifestUrls, child);
                    else pushUnique(result.directUrls, child);
                }
                return;
            }
            if (typeof child === 'object') visit(child, depth + 1, lower);
        });
    };
    visit(payload, 0, '');
    return result;
}

function inspectJsonUrls(json, baseUrl) {
    if (!json || typeof json !== 'object') return '';
    const urls = urlsFromObject(json);
    if (urls.length === 0) return '';
    return resolveUrl(pickBestUrl(urls), baseUrl);
}

function looksLikeManifestUrl(url) {
    return /\.mpd(?:[?#]|$)/i.test(url) || /manifest/i.test(url);
}

async function resolveFromManifestText(text, baseUrl, host, quality, trackId, hints, depth) {
    if (depth > 4) return null;
    const decoded = decodeBase64Manifest(text);
    const trimmed = String(decoded || '').trim();
    if (!trimmed) return null;
    if (trimmed.indexOf('<MPD') >= 0 || /^<\?xml[\s\S]*<MPD/i.test(trimmed)) {
        return mergeMeta(analyzeMpd(trimmed, baseUrl, host, quality, trackId), hints);
    }
    if (trimmed.charAt(0) === '{' || trimmed.charAt(0) === '[') {
        let parsed;
        try {
            parsed = JSON.parse(trimmed);
        } catch (_) {
            parsed = null;
        }
        if (parsed !== null) {
            const direct = inspectJsonUrls(parsed, baseUrl);
            if (direct) {
                if (looksLikeManifestUrl(direct)) {
                    const fetched = await fetchText(direct);
                    const resolved = await resolveFromManifestText(fetched, direct, host, quality, trackId, hints, depth + 1);
                    if (resolved) return resolved;
                }
                return mergeMeta({
                    url: direct,
                    mimeType: 'audio/flac',
                    codecs: 'flac',
                    sampleRate: null,
                    bitDepth: null,
                    variant: quality,
                }, hints);
            }
            // Nested manifest/url wrappers inside a JSON manifest.
            const nested = extractPayloadCandidates(parsed);
            for (const candidate of nested.manifests) {
                const resolved = await resolveFromManifestText(typeof candidate === 'string' ? candidate : JSON.stringify(candidate), baseUrl, host, quality, trackId, hints, depth + 1);
                if (resolved) return resolved;
            }
            for (const candidate of nested.directUrls) {
                const url = resolveUrl(candidate, baseUrl);
                if (url) {
                    if (looksLikeManifestUrl(url)) {
                        const fetched = await fetchText(url);
                        const resolved = await resolveFromManifestText(fetched, url, host, quality, trackId, hints, depth + 1);
                        if (resolved) return resolved;
                    } else {
                        return mergeMeta({
                            url,
                            mimeType: 'audio/flac',
                            codecs: 'flac',
                            sampleRate: null,
                            bitDepth: null,
                            variant: quality,
                        }, hints);
                    }
                }
            }
        }
    }
    const directMatch = trimmed.match(/https?:\/\/[^\s"'<>]+/);
    if (directMatch) {
        let url = decodeXmlEntities(directMatch[0]);
        if (looksLikeManifestUrl(url)) {
            const fetched = await fetchText(url);
            return await resolveFromManifestText(fetched, url, host, quality, trackId, hints, depth + 1);
        }
        return mergeMeta({
            url,
            mimeType: 'audio/flac',
            codecs: 'flac',
            sampleRate: null,
            bitDepth: null,
            variant: quality,
        }, hints);
    }
    return null;
}

function finalizeStream(result, quality) {
    if (!result || (!result.url && !result.inlineManifest)) return null;
    const headers = requestHeaders();
    const output = {
        streamUrl: result.url,
        headers,
        provider: 'Monochrome',
        variant: result.variant || quality || 'HI_RES_LOSSLESS',
        expiresInSeconds: 300,
    };
    const mimeType = result.mimeType || (result.inlineManifest ? 'application/dash+xml' : 'audio/flac');
    output.mimeType = mimeType;
    if (result.codecs) output.codecs = result.codecs;
    else output.codecs = mimeType === 'application/dash+xml' ? 'flac' : 'flac';
    if (result.sampleRate) output.sampleRate = result.sampleRate;
    if (result.bitDepth) output.bitDepth = result.bitDepth;
    if (result.inlineManifest) output.inlineManifest = result.inlineManifest;
    return output;
}

async function resolveFromPayload(payload, host, quality, trackId) {
    const hints = extractHints(payload);
    if (!hints.variant) hints.variant = quality;
    const candidates = extractPayloadCandidates(payload);
    const base = host + '/';

    // 1. Explicit manifest payloads (base64 JSON with urls, base64 DASH MPD, or plain text).
    for (const manifest of candidates.manifests) {
        let value = manifest;
        if (value && typeof value === 'object') {
            const direct = inspectJsonUrls(value, base);
            if (direct) {
                return mergeMeta({
                    url: direct,
                    mimeType: 'audio/flac',
                    codecs: 'flac',
                    sampleRate: null,
                    bitDepth: null,
                    variant: quality,
                }, hints);
            }
            value = JSON.stringify(value);
        }
        const resolved = await resolveFromManifestText(value, base, host, quality, trackId, hints, 0);
        if (resolved) return resolved;
    }

    // 2. Manifest URL (signed manifest fetched with the mandatory headers).
    for (const manifestUrl of candidates.manifestUrls) {
        const url = resolveUrl(typeof manifestUrl === 'string' ? manifestUrl : (manifestUrl && (manifestUrl.url || manifestUrl.uri)), base);
        if (!url) continue;
        try {
            const text = await fetchText(url);
            const resolved = await resolveFromManifestText(text, url, host, quality, trackId, hints, 0);
            if (resolved) return resolved;
            const trimmed = String(text || '').trim();
            if (/^https?:\/\//i.test(trimmed)) {
                return mergeMeta({ url: trimmed, mimeType: 'audio/flac', codecs: 'flac', sampleRate: null, bitDepth: null, variant: quality }, hints);
            }
        } catch (_) {
            // Try the next candidate/host.
        }
    }

    // 3. Direct url lists ("urls": [...]) — pick the best FLAC/lossless entry.
    if (candidates.urlLists.length > 0) {
        const picked = pickBestUrl(candidates.urlLists);
        if (picked) {
            const url = resolveUrl(picked, base);
            if (looksLikeManifestUrl(url)) {
                try {
                    const text = await fetchText(url);
                    const resolved = await resolveFromManifestText(text, url, host, quality, trackId, hints, 0);
                    if (resolved) return resolved;
                } catch (_) { /* fall through to direct */ }
            }
            return mergeMeta({
                url,
                mimeType: 'audio/flac',
                codecs: 'flac',
                sampleRate: null,
                bitDepth: null,
                variant: quality,
            }, hints);
        }
    }

    // 4. Direct stream URLs (url / streamUrl / OriginalTrackUrl).
    for (const direct of candidates.directUrls) {
        if (typeof direct !== 'string') continue;
        const url = resolveUrl(direct, base);
        if (!url) continue;
        if (looksLikeManifestUrl(url)) {
            try {
                const text = await fetchText(url);
                const resolved = await resolveFromManifestText(text, url, host, quality, trackId, hints, 0);
                if (resolved) return resolved;
            } catch (_) { /* fall through */ }
        }
        return mergeMeta({
            url,
            mimeType: 'audio/flac',
            codecs: 'flac',
            sampleRate: null,
            bitDepth: null,
            variant: quality,
        }, hints);
    }
    return null;
}

async function legacyGetTrackStreamUrl(trackId, quality, _context) {
    const id = cleanText(trackId);
    if (!id) throw new Error('Missing Monochrome track id');
    const requestedQuality = cleanText(quality).toUpperCase() || 'HI_RES_LOSSLESS';
    const path = '/api/v1/tracks/' + encodeURIComponent(id) + '/playbackinfo?' + PLAYBACK_QUERY;
    let lastError = null;
    for (const host of MONOCHROME_HOSTS) {
        try {
            const response = await fetch(host + path, { method: 'GET', headers: requestHeaders() });
            if (!response.ok) {
                lastError = new Error('Monochrome playback info failed with HTTP ' + response.status);
                continue;
            }
            const text = await response.text();
            const trimmed = String(text || '').trim();
            if (trimmed.length === 0 || trimmed.charAt(0) === '<') {
                lastError = new Error('Monochrome returned a non-JSON playback response');
                continue;
            }
            let payload;
            try {
                payload = JSON.parse(trimmed);
            } catch (_) {
                lastError = new Error('Monochrome returned invalid playback JSON');
                continue;
            }
            const resolved = await resolveFromPayload(payload, host, requestedQuality, id);
            const stream = finalizeStream(resolved, requestedQuality);
            if (stream) return stream;
            lastError = new Error('Monochrome playback response did not contain a playable manifest');
        } catch (error) {
            lastError = error instanceof Error ? error : new Error(String(error));
        }
    }
    throw lastError || new Error('Could not resolve a Monochrome FLAC stream');
}

function streamQualityQuery(quality) {
    const q = cleanText(quality).toUpperCase();
    if (q === 'LOW') return 'low';
    if (q === 'HIGH') return 'high';
    return 'lossless';
}

async function fetchPlayGrant(host, trackId, query, token) {
    const url =
        host +
        '/v2/play/' +
        encodeURIComponent(trackId) +
        '?q=' +
        query +
        (token ? '&s=' + encodeURIComponent(token) : '');
    const response = await fetch(url, { method: 'GET', headers: requestHeaders() });
    if (response.status === 401) return { sessionRequired: true };
    if (!response.ok) {
        const error = new Error('Monochrome playback failed with HTTP ' + response.status);
        error.status = response.status;
        throw error;
    }
    const text = await response.text();
    const trimmed = String(text || '').trim();
    if (trimmed.length === 0 || trimmed.charAt(0) === '<') {
        throw new Error('Monochrome returned a non-JSON playback response');
    }
    let data;
    try {
        data = JSON.parse(trimmed);
    } catch (_) {
        throw new Error('Monochrome returned invalid playback JSON');
    }
    const rawUrl = cleanText(data && (data.url || (data.data && data.data.url)));
    if (!rawUrl) throw new Error('Monochrome playback response did not contain a stream URL');
    const streamUrl = resolveUrl(rawUrl, host);
    if (!/^https?:\/\//i.test(streamUrl)) {
        throw new Error('Monochrome playback response did not contain a valid stream URL');
    }
    return { data: data || {}, streamUrl };
}

function buildStreamResult(data, streamUrl, query, requestedQuality) {
    const format = cleanText(data.format || data.codec || '').toLowerCase();
    const isFlac = format.indexOf('flac') >= 0 || (data.lossless === true && format.length === 0);
    const lossless = data.lossless === true || isFlac;
    let mimeType;
    let codecs;
    if (isFlac) {
        mimeType = 'audio/flac';
        codecs = 'flac';
    } else if (format.indexOf('mp4') >= 0 || format.indexOf('aac') >= 0 || format.indexOf('m4a') >= 0) {
        mimeType = 'audio/mp4';
        codecs = format || 'aac';
    } else if (format.indexOf('mpeg') >= 0 || format.indexOf('mp3') >= 0) {
        mimeType = 'audio/mpeg';
        codecs = 'mp3';
    } else if (format.indexOf('ogg') >= 0 || format.indexOf('opus') >= 0) {
        mimeType = 'audio/ogg';
        codecs = format || 'opus';
    } else if (format.indexOf('wav') >= 0) {
        mimeType = 'audio/wav';
        codecs = 'pcm';
    } else if (lossless) {
        mimeType = 'audio/flac';
        codecs = 'flac';
    } else {
        // Unknown lossy format: let ExoPlayer sniff it instead of forcing a FLAC decoder.
        mimeType = 'application/octet-stream';
        codecs = format;
    }
    const nowSec = Math.floor(Date.now() / 1000);
    const exp = Number(data.exp);
    const expiresInSeconds =
        Number.isFinite(exp) && exp > nowSec ? Math.max(30, Math.min(3600, Math.round(exp - nowSec))) : 300;
    const quality = cleanText(data.quality).toUpperCase();
    const output = {
        streamUrl,
        headers: audioHeaders(),
        provider: 'Monochrome',
        variant: quality || (lossless ? requestedQuality || 'LOSSLESS' : 'HIGH'),
        mimeType,
        codecs,
        expiresInSeconds,
    };
    if (!output.codecs) delete output.codecs;
    const bitrate = Number(data.bitrate);
    if (Number.isFinite(bitrate) && bitrate > 0) {
        output.bitrate = bitrate >= 10000 ? Math.round(bitrate / 1000) : Math.round(bitrate);
    }
    return output;
}

async function getTrackStreamUrl(trackId, quality, _context) {
    const id = cleanText(trackId);
    if (!id) throw new Error('Missing Monochrome track id');
    const requestedQuality = cleanText(quality).toUpperCase() || 'HI_RES_LOSSLESS';
    const query = streamQualityQuery(requestedQuality);
    const cacheKey = id + '|' + query;
    const cached = streamCache.get(cacheKey);
    if (cached && cached.expires > Date.now()) {
        return Object.assign({}, cached.value, { headers: Object.assign({}, cached.value.headers) });
    }
    let lastError = null;
    for (const host of MONOCHROME_API_HOSTS) {
        try {
            let token = await requestMonochromeSession('1');
            let grant = await fetchPlayGrant(host, id, query, token);
            if (grant.sessionRequired) {
                token = await requestMonochromeSession('2');
                grant = await fetchPlayGrant(host, id, query, token);
            }
            if (grant.sessionRequired) {
                lastError = new Error('Monochrome playback session was rejected');
                continue;
            }
            const stream = buildStreamResult(grant.data, grant.streamUrl, query, requestedQuality);
            const ttl = Math.max(15_000, Math.min(STREAM_CACHE_TTL_MS, stream.expiresInSeconds * 1000 - 10_000));
            streamCache.set(cacheKey, { value: stream, expires: Date.now() + ttl });
            pruneCache(streamCache, 64);
            return stream;
        } catch (error) {
            lastError = error;
        }
    }
    throw lastError || new Error('Could not resolve a Monochrome FLAC stream');
}

module.exports = {
    id: 'c5c1d2b4-6f4a-4d7e-9b2c-8a7f1e3d5a90',
    name: 'Monochrome',
    displayName: 'Monochrome',
    version: '1.0.1',
    author: 'monochrome-music',
    description: 'Stream Hi-Res and lossless FLAC tracks matched through the Monochrome proxy API.',
    homepage: MONOCHROME_ORIGIN,
    repository: 'https://github.com/rukamori/ArchiveTune',
    license: 'GPL-3.0-only',
    labels: ['Hi-Res', 'Lossless'],
    tags: ['Hi-Res', 'Lossless'],
    searchTracks,
    getTrackStreamUrl,
};
