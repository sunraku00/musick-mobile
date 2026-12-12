import { registerPlugin, type PluginListenerHandle } from '@capacitor/core';
import type { SearchResult, StreamInfo, Track } from '../shared/types';

export interface NativePlaybackStateEvent {
  status: 'idle' | 'loading' | 'playing' | 'paused' | 'error';
  positionSec: number;
  durationSec: number;
  error?: string;
}

export interface NativeLyricsResponse {
  found: boolean;
  syncedLyrics?: string;
  plainLyrics?: string;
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
  fetchLyrics(options: {
    title: string;
    artist: string;
    durationSec?: number;
  }): Promise<NativeLyricsResponse>;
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
}

export const MusickBridge = registerPlugin<MusickBridgePlugin>('MusickBridge');
