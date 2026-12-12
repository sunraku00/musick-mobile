import type { Track } from '../shared/types';

export function shuffleFisherYates<T>(items: readonly T[]): T[] {
  const arr = [...items];
  for (let i = arr.length - 1; i > 0; i--) {
    const j = Math.floor(Math.random() * (i + 1));
    [arr[i], arr[j]] = [arr[j], arr[i]];
  }
  return arr;
}

export function normalizeBaseTitle(title: string): string {
  return String(title || '')
    .replace(/[([](?:official\s+(?:music\s+)?video|official\s+audio|audio|video|visualizer|lyric\s+video|lyrics|video\s+clip|clip\s+officiel|live|acoustic|akustik|cover|remix)[)\]]/gi, '')
    .toLowerCase()
    .replace(/[^a-z0-9\p{L}\p{N}]+/gu, '');
}

export interface SmartMixInput {
  readonly clickedTrack: Track;
  readonly historyTracks?: readonly Track[];
  readonly likedTracks?: readonly Track[];
  readonly relatedTracks?: readonly Track[];
  readonly maxUpcoming?: number;
}

/**
 * Membangun daftar lagu berikutnya secara acak dari campuran:
 * 1) Lagu yang sering didengar (riwayat) + Lagu Disukai
 * 2) Rekomendasi lagu terkait (Radio YouTube Music)
 * Menyaring duplikat videoId dan lagu berjudul dasar sama dengan lagu yang baru diklik.
 */
export function buildSmartMixQueue({
  clickedTrack,
  historyTracks = [],
  likedTracks = [],
  relatedTracks = [],
  maxUpcoming = 24,
}: SmartMixInput): Track[] {
  const clickedKey = clickedTrack.sourceId || clickedTrack.id;
  const clickedBaseTitle = normalizeBaseTitle(clickedTrack.title);

  const seenKeys = new Set<string>([clickedKey]);
  const seenBaseTitles = new Set<string>(clickedBaseTitle ? [clickedBaseTitle] : []);

  const acceptTrack = (t: Track): boolean => {
    if (!t || t.isAvailable === false) return false;
    const key = t.sourceId || t.id;
    if (!key || seenKeys.has(key)) return false;
    const baseTitle = normalizeBaseTitle(t.title);
    if (clickedBaseTitle && baseTitle === clickedBaseTitle) return false;
    if (baseTitle && seenBaseTitles.has(baseTitle)) return false;

    seenKeys.add(key);
    if (baseTitle) seenBaseTitles.add(baseTitle);
    return true;
  };

  // 1. Kumpulkan kandidat lokal (sering didengar + favorit), acak dengan Fisher-Yates
  const localPoolRaw = shuffleFisherYates([...historyTracks, ...likedTracks]);
  const localSelected: Track[] = [];
  const localLimit = Math.min(10, Math.ceil(maxUpcoming * 0.45));
  for (const t of localPoolRaw) {
    if (acceptTrack(t)) {
      localSelected.push(t);
      if (localSelected.length >= localLimit) break;
    }
  }

  // 2. Kumpulkan kandidat Radio YouTube Music, acak dengan Fisher-Yates
  const relatedRaw = shuffleFisherYates(relatedTracks);
  const relatedSelected: Track[] = [];
  for (const t of relatedRaw) {
    if (acceptTrack(t)) {
      relatedSelected.push(t);
      if (localSelected.length + relatedSelected.length >= maxUpcoming) break;
    }
  }

  // 3. Gabungkan dan acak kembali agar urutan tidak monoton (lokal semua dulu atau radio semua dulu)
  return shuffleFisherYates([...localSelected, ...relatedSelected]).slice(0, maxUpcoming);
}

