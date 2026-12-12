/**
 * Entitas domain inti yang dibagikan antara Main, Preload, dan Renderer.
 */

export interface ArtistRef {
  readonly id: string;
  readonly name: string;
}

export interface AlbumRef {
  readonly id: string;
  readonly title: string;
  readonly coverUrl?: string;
  readonly year?: number;
}

export interface Track {
  readonly id: string;
  readonly source: string;
  readonly sourceId: string;
  readonly title: string;
  readonly artists: readonly ArtistRef[];
  readonly album?: AlbumRef;
  readonly durationSec: number;
  readonly coverUrl?: string;
  readonly isAvailable: boolean;
}

export interface Artist {
  readonly id: string;
  readonly source: string;
  readonly sourceId: string;
  readonly name: string;
  readonly imageUrl?: string;
  readonly topTracks?: readonly Track[];
  readonly albums?: readonly AlbumRef[];
}

export interface Album {
  readonly id: string;
  readonly source: string;
  readonly sourceId: string;
  readonly title: string;
  readonly artists: readonly ArtistRef[];
  readonly year?: number;
  readonly coverUrl?: string;
  readonly tracks?: readonly Track[];
}

export interface SearchResult {
  readonly query: string;
  readonly tracks: readonly Track[];
  readonly artists: readonly Artist[];
  readonly albums: readonly Album[];
}

export interface StreamInfo {
  readonly url: string;
  readonly mimeType?: string;
  readonly bitrateKbps?: number;
  readonly expiresAt?: number;
  readonly formatId?: string;
  readonly vcodec?: string;
  readonly acodec?: string;
  readonly abr?: number;
  readonly extractMs?: number;
  readonly bridgeQueueWaitMs?: number;
  readonly fromCache?: boolean;
}

export interface SourceMeta {
  readonly id: string;
  readonly name: string;
}

export interface Playlist {
  readonly id: number;
  readonly name: string;
  readonly description?: string;
  readonly trackCount: number;
  readonly createdAt: string;
  readonly updatedAt: string;
}

export interface PlaylistTrackItem extends Track {
  readonly playlistTrackId: number;
  readonly position: number;
  readonly addedAt: string;
}

export interface PlaylistDetails extends Playlist {
  readonly tracks: readonly PlaylistTrackItem[];
}

export interface LyricsLine {
  readonly text: string;
  readonly startMs: number;
  readonly endMs: number;
}

export interface LyricsResult {
  readonly available: boolean;
  readonly hasTimestamps: boolean;
  readonly lines: readonly LyricsLine[];
  readonly text: string;
  readonly source: string | null;
}

export interface LyricsCandidate {
  readonly id?: number;
  readonly trackName: string;
  readonly artistName: string;
  readonly albumName?: string;
  readonly durationSec: number;
  readonly hasTimestamps: boolean;
  readonly lines: readonly LyricsLine[];
  readonly text: string;
  readonly source: string;
}

export interface SavedTrackLyrics {
  readonly sourceId: string;
  readonly hasCustom: boolean;
  readonly lyrics: LyricsResult | null;
  readonly offsetMs: number;
}

export interface FloatingLyricsPayload {
  readonly visible: boolean;
  readonly title: string;
  readonly artist: string;
  readonly coverUrl?: string;
  readonly currentLine: string;
  readonly nextLine: string;
  readonly activeWords: number;
  readonly totalWords: number;
  readonly theme: 'dark' | 'light';
}
