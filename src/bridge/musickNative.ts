import { registerPlugin, type PluginListenerHandle } from '@capacitor/core';
import type { SearchResult, StreamInfo, Track } from '../shared/types';

export interface NativePlaybackStateEvent {
  status: 'idle' | 'loading' | 'playing' | 'paused' | 'error';
  positionSec: number;
  durationSec: number;
  currentIndex?: number;
  error?: string;
}

export interface NativeLyricsResponse {
  found: boolean;
  syncedLyrics?: string;
  plainLyrics?: string;
  source?: string;
}

export interface DownloadProgressEvent {
  videoId: string;
  downloadedBytes: number;
  totalBytes: number;
  percent: number;
}

export interface MusickBridgePlugin {
  search(options: { query: string }): Promise<SearchResult>;
  resolveStream(options: { videoId: string }): Promise<StreamInfo>;
  getRelatedTracks(options: { videoId: string }): Promise<{ tracks: Track[] }>;
  playNativeTrack(options: {
    videoId: string;
    title: string;
    artist: string;
    coverUrl?: string;
    startPositionSec?: number;
  }): Promise<StreamInfo>;
  setNativePlaying(options: { playing: boolean }): Promise<void>;
  seekNative(options: { positionSec: number }): Promise<void>;
  setNavAvailability(options: { hasNext: boolean; hasPrevious: boolean }): Promise<void>;
  getPlaybackState(): Promise<NativePlaybackStateEvent>;
  syncQueue(options: {
    queue: Array<{ videoId: string; title: string; artist: string; coverUrl: string }>;
    currentIndex: number;
    repeatMode: 'off' | 'all' | 'one';
  }): Promise<void>;
  fetchLyrics(options: {
    videoId?: string;
    title: string;
    artist: string;
    durationSec?: number;
    providers?: string[];
  }): Promise<NativeLyricsResponse>;
  getCollectionDetail(options: {
    type: 'artist' | 'album';
    url: string;
  }): Promise<{ title: string; subtitle: string; coverUrl: string; tracks: Track[] }>;
  downloadTrack(options: { videoId: string }): Promise<{ videoId: string; sizeBytes: number }>;
  deleteOfflineTrack(options: { videoId: string }): Promise<void>;
  listOfflineIds(): Promise<{ videoIds: string[] }>;
  addListener(
    eventName: 'playbackState',
    listenerFunc: (event: NativePlaybackStateEvent) => void
  ): Promise<PluginListenerHandle>;
  addListener(
    eventName: 'playbackEnded',
    listenerFunc: () => void
  ): Promise<PluginListenerHandle>;
  addListener(
    eventName: 'mediaAction',
    listenerFunc: (event: { action: 'next' | 'previous' }) => void
  ): Promise<PluginListenerHandle>;
  addListener(
    eventName: 'downloadProgress',
    listenerFunc: (event: DownloadProgressEvent) => void
  ): Promise<PluginListenerHandle>;
  addListener(
    eventName: 'nativeTrackChanged',
    listenerFunc: (event: { index: number }) => void
  ): Promise<PluginListenerHandle>;
}

export const MusickBridge = registerPlugin<MusickBridgePlugin>('MusickBridge');
