import type { Track } from '../shared/types';

const STORAGE_KEY = 'musick.mobile.library.v1';
const PLAYER_SNAPSHOT_KEY = 'musick.mobile.player.v1';

export interface PlayerSnapshot {
  queue: Track[];
  currentIndex: number;
  positionSec: number;
  repeatMode: 'off' | 'all' | 'one';
  isShuffled: boolean;
}

export function loadPlayerSnapshot(): PlayerSnapshot | null {
  try {
    const raw = localStorage.getItem(PLAYER_SNAPSHOT_KEY);
    if (!raw) return null;
    const parsed = JSON.parse(raw) as Partial<PlayerSnapshot>;
    if (!Array.isArray(parsed.queue) || parsed.queue.length === 0) return null;
    return {
      queue: parsed.queue,
      currentIndex: typeof parsed.currentIndex === 'number' ? parsed.currentIndex : 0,
      positionSec: typeof parsed.positionSec === 'number' ? parsed.positionSec : 0,
      repeatMode: parsed.repeatMode === 'all' || parsed.repeatMode === 'one' ? parsed.repeatMode : 'off',
      isShuffled: Boolean(parsed.isShuffled),
    };
  } catch {
    return null;
  }
}

export function savePlayerSnapshot(snapshot: PlayerSnapshot): void {
  try {
    if (!snapshot.queue || snapshot.queue.length === 0) return;
    localStorage.setItem(PLAYER_SNAPSHOT_KEY, JSON.stringify(snapshot));
  } catch {
    // Abaikan jika kuota penyimpanan penuh
  }
}

export interface LocalPlaylist {
  id: string;
  name: string;
  tracks: Track[];
  createdAt: string;
  updatedAt: string;
}

export interface OfflineTrackItem extends Track {
  sizeBytes: number;
  downloadedAt: string;
}

export type LyricsProviderId = 'betterlyrics' | 'lrclib' | 'lyricsplus' | 'kugou' | 'youtube';

export interface LyricsProviderConfig {
  id: LyricsProviderId;
  label: string;
  description: string;
  enabled: boolean;
}

export const DEFAULT_LYRICS_PROVIDERS: LyricsProviderConfig[] = [
  { id: 'betterlyrics', label: 'Better Lyrics', description: 'Lirik sinkron dari Better Lyrics API', enabled: true },
  { id: 'lrclib', label: 'LrcLib', description: 'Database lirik sinkron dari komunitas', enabled: true },
  { id: 'lyricsplus', label: 'LyricsPlus', description: 'Lirik sinkron dari berbagai sumber', enabled: true },
  { id: 'kugou', label: 'KuGou', description: 'Mengambil lirik dari platform KuGou', enabled: true },
  { id: 'youtube', label: 'YouTube Music', description: 'Fallback subtitle/lirik dari YouTube', enabled: true },
];

export interface LocalLibraryData {
  likedTracks: Track[];
  playlists: LocalPlaylist[];
  offlineTracks: OfflineTrackItem[];
  historyTracks: Track[];
  recentQueries: string[];
  theme: 'dark' | 'light';
  lyricsProviders: LyricsProviderConfig[];
}

const DEFAULT_LIBRARY: LocalLibraryData = {
  likedTracks: [],
  playlists: [],
  offlineTracks: [],
  historyTracks: [],
  recentQueries: [],
  theme: 'dark',
  lyricsProviders: DEFAULT_LYRICS_PROVIDERS,
};

function trackKey(track: Track): string {
  return track.sourceId || track.id;
}

export function loadLibrary(): LocalLibraryData {
  try {
    const raw = localStorage.getItem(STORAGE_KEY);
    if (!raw) return { ...DEFAULT_LIBRARY };
    const parsed = JSON.parse(raw) as Partial<LocalLibraryData>;
    return {
      likedTracks: Array.isArray(parsed.likedTracks) ? parsed.likedTracks : [],
      playlists: Array.isArray(parsed.playlists) ? parsed.playlists : [],
      offlineTracks: Array.isArray(parsed.offlineTracks) ? parsed.offlineTracks : [],
      historyTracks: Array.isArray(parsed.historyTracks) ? parsed.historyTracks : [],
      recentQueries: Array.isArray(parsed.recentQueries) ? parsed.recentQueries : [],
      theme: parsed.theme === 'light' ? 'light' : 'dark',
      lyricsProviders: Array.isArray(parsed.lyricsProviders) && parsed.lyricsProviders.length > 0
        ? parsed.lyricsProviders
        : DEFAULT_LYRICS_PROVIDERS,
    };
  } catch {
    return { ...DEFAULT_LIBRARY };
  }
}

export function saveLibrary(data: LocalLibraryData): void {
  try {
    localStorage.setItem(STORAGE_KEY, JSON.stringify(data));
  } catch {
    // Abaikan jika kuota penyimpanan penuh
  }
}

export function isTrackLiked(likedTracks: readonly Track[], track: Track | null | undefined): boolean {
  if (!track) return false;
  const key = trackKey(track);
  return likedTracks.some((t) => trackKey(t) === key);
}

export function toggleLikedTrack(likedTracks: readonly Track[], track: Track): Track[] {
  const key = trackKey(track);
  const exists = likedTracks.some((t) => trackKey(t) === key);
  if (exists) {
    return likedTracks.filter((t) => trackKey(t) !== key);
  }
  return [track, ...likedTracks];
}

export function recordHistoryTrack(historyTracks: readonly Track[], track: Track, maxItems = 40): Track[] {
  const key = trackKey(track);
  const filtered = historyTracks.filter((t) => trackKey(t) !== key);
  return [track, ...filtered].slice(0, maxItems);
}

export function recordSearchQuery(queries: readonly string[], query: string, maxItems = 10): string[] {
  const clean = query.trim();
  if (!clean) return [...queries];
  const filtered = queries.filter((q) => q.toLowerCase() !== clean.toLowerCase());
  return [clean, ...filtered].slice(0, maxItems);
}

export function createPlaylist(playlists: readonly LocalPlaylist[], name: string): LocalPlaylist[] {
  const clean = name.trim();
  if (!clean) return [...playlists];
  const now = new Date().toISOString();
  const next: LocalPlaylist = {
    id: `pl_${Date.now()}_${Math.random().toString(36).slice(2, 7)}`,
    name: clean,
    tracks: [],
    createdAt: now,
    updatedAt: now,
  };
  return [next, ...playlists];
}

export function deletePlaylist(playlists: readonly LocalPlaylist[], playlistId: string): LocalPlaylist[] {
  return playlists.filter((p) => p.id !== playlistId);
}

export function addTrackToPlaylist(
  playlists: readonly LocalPlaylist[],
  playlistId: string,
  track: Track
): LocalPlaylist[] {
  const key = trackKey(track);
  const now = new Date().toISOString();
  return playlists.map((p) => {
    if (p.id !== playlistId) return p;
    if (p.tracks.some((t) => trackKey(t) === key)) return p;
    return {
      ...p,
      tracks: [...p.tracks, track],
      updatedAt: now,
    };
  });
}

export function removeTrackFromPlaylist(
  playlists: readonly LocalPlaylist[],
  playlistId: string,
  track: Track
): LocalPlaylist[] {
  const key = trackKey(track);
  const now = new Date().toISOString();
  return playlists.map((p) => {
    if (p.id !== playlistId) return p;
    return {
      ...p,
      tracks: p.tracks.filter((t) => trackKey(t) !== key),
      updatedAt: now,
    };
  });
}

export function reorderItems<T>(items: readonly T[], fromIndex: number, toIndex: number): T[] {
  if (
    fromIndex < 0 ||
    toIndex < 0 ||
    fromIndex >= items.length ||
    toIndex >= items.length ||
    fromIndex === toIndex
  ) {
    return [...items];
  }
  const next = [...items];
  const [moved] = next.splice(fromIndex, 1);
  next.splice(toIndex, 0, moved);
  return next;
}

export function reorderPlaylistTracks(
  playlists: readonly LocalPlaylist[],
  playlistId: string,
  fromIndex: number,
  toIndex: number
): LocalPlaylist[] {
  const now = new Date().toISOString();
  return playlists.map((p) => {
    if (p.id !== playlistId) return p;
    return {
      ...p,
      tracks: reorderItems(p.tracks, fromIndex, toIndex),
      updatedAt: now,
    };
  });
}

export function upsertOfflineTrack(
  offlineTracks: readonly OfflineTrackItem[],
  track: Track,
  sizeBytes: number
): OfflineTrackItem[] {
  const key = trackKey(track);
  const filtered = offlineTracks.filter((t) => trackKey(t) !== key);
  const next: OfflineTrackItem = {
    ...track,
    sizeBytes,
    downloadedAt: new Date().toISOString(),
  };
  return [next, ...filtered];
}

export function removeOfflineTrack(
  offlineTracks: readonly OfflineTrackItem[],
  videoIdOrTrackId: string
): OfflineTrackItem[] {
  const clean = videoIdOrTrackId.replace(/^ytmusic:/, '');
  return offlineTracks.filter((t) => trackKey(t) !== clean && t.id !== videoIdOrTrackId);
}

function normalizeImportedTrack(raw: unknown): Track | null {
  if (!raw || typeof raw !== 'object') return null;
  const obj = raw as Record<string, unknown>;
  const sourceId = typeof obj.sourceId === 'string' && obj.sourceId
    ? obj.sourceId
    : typeof obj.id === 'string'
      ? obj.id.replace(/^ytmusic:/, '')
      : '';
  const title = typeof obj.title === 'string' ? obj.title : '';
  if (!sourceId || !title) return null;

  const artistsRaw = Array.isArray(obj.artists) ? obj.artists : [];
  const artists = artistsRaw
    .map((a) => {
      if (a && typeof a === 'object' && typeof (a as Record<string, unknown>).name === 'string') {
        const rec = a as Record<string, unknown>;
        return { id: String(rec.id || ''), name: String(rec.name) };
      }
      return null;
    })
    .filter((a): a is { id: string; name: string } => a !== null);

  return {
    id: typeof obj.id === 'string' && obj.id ? obj.id : `ytmusic:${sourceId}`,
    source: typeof obj.source === 'string' && obj.source ? obj.source : 'ytmusic',
    sourceId,
    title,
    artists: artists.length > 0 ? artists : [{ id: '', name: 'Artis Tidak Diketahui' }],
    durationSec: typeof obj.durationSec === 'number' ? obj.durationSec : 0,
    coverUrl: typeof obj.coverUrl === 'string' ? obj.coverUrl : '',
    isAvailable: obj.isAvailable !== false,
  };
}

export function exportLibraryBackupJson(data: LocalLibraryData): string {
  return JSON.stringify(
    {
      version: 1,
      exportedAt: new Date().toISOString(),
      source: 'musick-mobile',
      likedTracks: data.likedTracks,
      playlists: data.playlists,
      historyTracks: data.historyTracks,
    },
    null,
    2
  );
}

export function importLibraryBackupJson(
  current: LocalLibraryData,
  jsonText: string
): { data: LocalLibraryData; importedLikes: number; importedPlaylists: number } {
  const parsed = JSON.parse(jsonText) as Record<string, unknown>;
  if (!parsed || typeof parsed !== 'object') {
    throw new Error('Format JSON tidak valid');
  }

  const rawLikes = Array.isArray(parsed.likedTracks)
    ? parsed.likedTracks
    : Array.isArray(parsed.likes)
      ? parsed.likes
      : [];
  const nextLikes = [...current.likedTracks];
  const seenLikes = new Set(nextLikes.map(trackKey));
  let importedLikes = 0;

  for (const item of rawLikes) {
    const track = normalizeImportedTrack(item);
    if (track && !seenLikes.has(trackKey(track))) {
      seenLikes.add(trackKey(track));
      nextLikes.push(track);
      importedLikes++;
    }
  }

  const rawPlaylists = Array.isArray(parsed.playlists) ? parsed.playlists : [];
  const nextPlaylists = [...current.playlists];
  let importedPlaylists = 0;

  for (const item of rawPlaylists) {
    if (!item || typeof item !== 'object') continue;
    const pl = item as Record<string, unknown>;
    const name = typeof pl.name === 'string' ? pl.name.trim() : '';
    if (!name) continue;
    const rawTracks = Array.isArray(pl.tracks) ? pl.tracks : [];
    const tracks = rawTracks.map(normalizeImportedTrack).filter((t): t is Track => t !== null);
    const now = new Date().toISOString();
    nextPlaylists.push({
      id: `pl_imp_${Date.now()}_${Math.random().toString(36).slice(2, 7)}`,
      name,
      tracks,
      createdAt: typeof pl.createdAt === 'string' ? pl.createdAt : now,
      updatedAt: now,
    });
    importedPlaylists++;
  }

  const rawHistory = Array.isArray(parsed.historyTracks)
    ? parsed.historyTracks
    : Array.isArray(parsed.history)
      ? parsed.history
      : [];
  const nextHistory = [...current.historyTracks];
  const seenHistory = new Set(nextHistory.map(trackKey));
  for (const item of rawHistory) {
    const track = normalizeImportedTrack(item);
    if (track && !seenHistory.has(trackKey(track))) {
      seenHistory.add(trackKey(track));
      nextHistory.push(track);
    }
  }

  return {
    data: {
      ...current,
      likedTracks: nextLikes,
      playlists: nextPlaylists,
      historyTracks: nextHistory.slice(0, 40),
    },
    importedLikes,
    importedPlaylists,
  };
}
