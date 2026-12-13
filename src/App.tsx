import React, { useEffect, useMemo, useRef, useState } from 'react';
import logoImg from './assets/logo.png';
import { MusickBridge } from './bridge/musickNative';
import { PlayerStateMachine } from './shared/playerStateMachine';
import type { Album, Artist, LyricsResult, Track } from './shared/types';
import {
  addTrackToPlaylist,
  createPlaylist,
  deletePlaylist,
  exportLibraryBackupJson,
  importLibraryBackupJson,
  isTrackLiked,
  loadLibrary,
  loadPlayerSnapshot,
  recordHistoryTrack,
  recordSearchQuery,
  removeOfflineTrack,
  removeTrackFromPlaylist,
  reorderItems,
  reorderPlaylistTracks,
  saveLibrary,
  savePlayerSnapshot,
  toggleLikedTrack,
  upsertOfflineTrack,
  type LocalLibraryData,
  type LocalPlaylist,
} from './storage/localLibrary';
import { parseClientLrcText } from './utils/lrcParser';
import { buildSmartMixQueue } from './utils/smartQueue';

type MobileTab = 'home' | 'search' | 'library';
type LibraryTab = 'liked' | 'playlists' | 'offline';
type SearchTab = 'songs' | 'artists' | 'albums';
type NowPlayingTab = 'player' | 'lyrics' | 'queue';

function formatTime(sec: number): string {
  if (!Number.isFinite(sec) || sec <= 0) return '0:00';
  const total = Math.floor(sec);
  const mins = Math.floor(total / 60);
  const secs = total % 60;
  return `${mins}:${secs.toString().padStart(2, '0')}`;
}

export const App: React.FC = () => {
  const machine = useMemo(() => new PlayerStateMachine(), []);
  const [library, setLibrary] = useState<LocalLibraryData>(() => loadLibrary());
  const libraryRef = useRef(library);
  libraryRef.current = library;

  const [playerState, setPlayerState] = useState(() => machine.getState());
  const [tab, setTab] = useState<MobileTab>('search');
  const [libTab, setLibTab] = useState<LibraryTab>('liked');
  const [selectedPlaylistId, setSelectedPlaylistId] = useState<string | null>(null);

  const [query, setQuery] = useState('');
  const [results, setResults] = useState<Track[]>([]);
  const [searchArtists, setSearchArtists] = useState<Artist[]>([]);
  const [searchAlbums, setSearchAlbums] = useState<Album[]>([]);
  const [searchTab, setSearchTab] = useState<SearchTab>('songs');
  const [collectionDetail, setCollectionDetail] = useState<{
    type: 'artist' | 'album';
    title: string;
    subtitle: string;
    coverUrl: string;
    tracks: Track[];
  } | null>(null);
  const [isLoadingCollection, setIsLoadingCollection] = useState(false);
  const [downloadingIds, setDownloadingIds] = useState<Record<string, boolean>>({});
  const [downloadProgress, setDownloadProgress] = useState<Record<string, { title: string; percent: number; downloadedMb: string; totalMb: string }>>({});
  const [isSearching, setIsSearching] = useState(false);
  const [errorMsg, setErrorMsg] = useState<string | null>(null);

  const [nowPlayingOpen, setNowPlayingOpen] = useState(false);
  const [settingsOpen, setSettingsOpen] = useState(false);
  const [npTab, setNpTab] = useState<NowPlayingTab>('player');
  const [lyrics, setLyrics] = useState<LyricsResult | null>(null);
  const [isLoadingLyrics, setIsLoadingLyrics] = useState(false);

  const [newPlaylistName, setNewPlaylistName] = useState('');
  const [trackMenu, setTrackMenu] = useState<{ track: Track; top: number; right: number } | null>(null);
  const [playlistPickerTrack, setPlaylistPickerTrack] = useState<Track | null>(null);
  const [importText, setImportText] = useState('');
  const [toast, setToast] = useState<string | null>(null);
  const activeLyricRef = useRef<HTMLButtonElement | null>(null);
  const needsNativeLoadRef = useRef(false);
  const isRestoringRef = useRef(false);
  const skipNextResolveRef = useRef(false);
  const lastQueueSigRef = useRef('');
  const lastSnapshotSaveRef = useRef(0);
  const lastTrackIdRef = useRef<string | null>(null);
  const miniTouchStartY = useRef<number | null>(null);
  const miniTouchStartTime = useRef<number>(0);
  const npTouchStartY = useRef<number | null>(null);
  const npTouchStartTime = useRef<number>(0);
  const npDraggingRef = useRef(false);
  const npFromHeaderRef = useRef(false);
  const npBodyRef = useRef<HTMLDivElement | null>(null);
  const npOverlayRef = useRef<HTMLDivElement | null>(null);
  const dragListRef = useRef<HTMLDivElement | null>(null);
  const rowSwipeRef = useRef<{
    trackId: string;
    startX: number;
    startY: number;
    startTime: number;
    axis: 'none' | 'x' | 'y';
    offset: number;
  } | null>(null);
  const [dragState, setDragState] = useState<{
    listKey: 'liked' | 'playlist' | 'queue' | 'offline';
    fromIndex: number;
    overIndex: number;
  } | null>(null);

  const showToast = (msg: string) => {
    setToast(msg);
  };

  useEffect(() => {
    if (!toast) return;
    const t = window.setTimeout(() => setToast(null), 2600);
    return () => window.clearTimeout(t);
  }, [toast]);

  useEffect(() => {
    document.documentElement.setAttribute('data-theme', library.theme);
    saveLibrary(library);
  }, [library]);

  // Sinkronkan PlayerStateMachine dengan pemutar audio native Android (Media3 ExoPlayer)
  useEffect(() => {
    const unsubMachine = machine.subscribe((ev) => {
      if (ev.type === 'STATE_CHANGED') {
        setPlayerState(ev.state);
        const hasNext = ev.state.currentIndex < ev.state.queue.length - 1 || ev.state.repeatMode === 'all';
        const hasPrev = ev.state.queue.length > 0;
        void MusickBridge.setNavAvailability({ hasNext, hasPrevious: hasPrev }).catch(() => {});

        const currentId = ev.state.currentTrack?.id || null;
        const now = Date.now();
        if (currentId && (currentId !== lastTrackIdRef.current || now - lastSnapshotSaveRef.current > 2000)) {
          lastTrackIdRef.current = currentId;
          lastSnapshotSaveRef.current = now;
          savePlayerSnapshot({
            queue: ev.state.queue,
            currentIndex: ev.state.currentIndex,
            positionSec: ev.state.positionSec,
            repeatMode: ev.state.repeatMode,
            isShuffled: ev.state.isShuffled,
          });
        }

        const queueSig = `${ev.state.currentIndex}|${ev.state.repeatMode}|${ev.state.queue.map((t) => t.sourceId || t.id).join(',')}`;
        if (queueSig !== lastQueueSigRef.current) {
          lastQueueSigRef.current = queueSig;
          void MusickBridge.syncQueue({
            queue: ev.state.queue.map((t) => ({
              videoId: t.sourceId || t.id.replace('ytmusic:', ''),
              title: t.title,
              artist: t.artists.map((a) => a.name).join(', '),
              coverUrl: t.coverUrl || '',
            })),
            currentIndex: ev.state.currentIndex,
            repeatMode: ev.state.repeatMode,
          }).catch(() => {});
        }

        if (!isRestoringRef.current) {
          if (ev.state.status === 'paused') {
            void MusickBridge.setNativePlaying({ playing: false }).catch(() => {});
          } else if (ev.state.status === 'playing') {
            if (needsNativeLoadRef.current && ev.state.currentTrack) {
              needsNativeLoadRef.current = false;
              const track = ev.state.currentTrack;
              const videoId = track.sourceId || track.id.replace('ytmusic:', '');
              void MusickBridge.playNativeTrack({
                videoId,
                title: track.title,
                artist: track.artists.map((a) => a.name).join(', '),
                coverUrl: track.coverUrl || '',
                startPositionSec: ev.state.positionSec || 0,
              }).catch((err) => {
                showToast(err?.message || 'Gagal memutar lagu');
              });
            } else {
              void MusickBridge.setNativePlaying({ playing: true }).catch(() => {});
            }
          }
        }
      } else if (ev.type === 'NEED_RESOLVE') {
        needsNativeLoadRef.current = false;
        const track = ev.track;
        const videoId = track.sourceId || track.id.replace('ytmusic:', '');
        const artistName = track.artists.map((a) => a.name).join(', ');

        setLibrary((prev) => ({
          ...prev,
          historyTracks: recordHistoryTrack(prev.historyTracks, track),
        }));

        if (skipNextResolveRef.current) {
          skipNextResolveRef.current = false;
          machine.onStreamResolved(ev.playRequestId);
          return;
        }

        void MusickBridge.playNativeTrack({
          videoId,
          title: track.title,
          artist: artistName,
          coverUrl: track.coverUrl || '',
          startPositionSec: ev.startPositionSec || 0,
        })
          .then(() => {
            machine.onStreamResolved(ev.playRequestId);
          })
          .catch((err) => {
            const msg = err?.message || 'Gagal memutar lagu';
            machine.handleStreamError('NETWORK', msg);
            showToast(msg);
          });
      }
    });

    const p1 = MusickBridge.addListener('playbackState', (ev) => {
      const current = machine.getState();
      if (!current.currentTrack) return;
      if (ev.status === 'error' && ev.error) {
        machine.handleStreamError('NETWORK', ev.error);
        return;
      }
      if (ev.status === 'playing') {
        if (current.status === 'loading') {
          machine.onStreamResolved(current.playRequestId);
        } else if (current.status === 'paused') {
          machine.play();
        }
      } else if (ev.status === 'paused' && current.status === 'playing') {
        machine.pause();
      }
      if (ev.durationSec > 0 || ev.positionSec >= 0) {
        machine.onTimeUpdate(ev.positionSec, ev.durationSec || current.currentTrack.durationSec);
      }
    });

    const p2 = MusickBridge.addListener('playbackEnded', () => {
      machine.handleTrackEnded();
    });

    const p3 = MusickBridge.addListener('mediaAction', (ev) => {
      if (ev.action === 'next') {
        machine.next();
      } else if (ev.action === 'previous') {
        machine.previous();
      }
    });

    const p4 = MusickBridge.addListener('downloadProgress', (ev) => {
      setDownloadProgress((prev) => {
        const existing = prev[ev.videoId];
        if (!existing) return prev;
        return {
          ...prev,
          [ev.videoId]: {
            ...existing,
            percent: ev.percent >= 0 ? ev.percent : existing.percent,
            downloadedMb: (ev.downloadedBytes / (1024 * 1024)).toFixed(1),
            totalMb: ev.totalBytes > 0 ? (ev.totalBytes / (1024 * 1024)).toFixed(1) : '',
          },
        };
      });
    });

    const p5 = MusickBridge.addListener('nativeTrackChanged', (ev) => {
      const current = machine.getState();
      if (typeof ev.index === 'number' && ev.index >= 0 && ev.index < current.queue.length && ev.index !== current.currentIndex) {
        skipNextResolveRef.current = true;
        machine.playIndex(ev.index);
      }
    });

    const syncFromNative = () => {
      void MusickBridge.getPlaybackState()
        .then((nativeState) => {
          const current = machine.getState();
          if (
            typeof nativeState.currentIndex === 'number' &&
            nativeState.currentIndex >= 0 &&
            nativeState.currentIndex < current.queue.length &&
            nativeState.currentIndex !== current.currentIndex
          ) {
            skipNextResolveRef.current = true;
            machine.playIndex(nativeState.currentIndex);
          }
          if (nativeState.status === 'playing' || nativeState.status === 'loading') {
            needsNativeLoadRef.current = false;
            isRestoringRef.current = true;
            if (machine.getState().status === 'loading') {
              machine.onStreamResolved(machine.getState().playRequestId);
            } else {
              machine.play();
            }
            isRestoringRef.current = false;
            if (nativeState.durationSec > 0 || nativeState.positionSec >= 0) {
              machine.onTimeUpdate(nativeState.positionSec, nativeState.durationSec);
            }
          } else if (nativeState.status === 'paused') {
            needsNativeLoadRef.current = false;
            if (nativeState.durationSec > 0 || nativeState.positionSec >= 0) {
              machine.onTimeUpdate(nativeState.positionSec, nativeState.durationSec);
            }
          } else {
            needsNativeLoadRef.current = true;
          }
        })
        .catch(() => {
          needsNativeLoadRef.current = true;
        });
    };

    const handleVisibility = () => {
      if (document.visibilityState === 'visible') {
        syncFromNative();
      }
    };
    document.addEventListener('visibilitychange', handleVisibility);

    const snapshot = loadPlayerSnapshot();
    if (snapshot) {
      isRestoringRef.current = true;
      machine.restoreState(snapshot);
      isRestoringRef.current = false;
      syncFromNative();
    }

    return () => {
      document.removeEventListener('visibilitychange', handleVisibility);
      unsubMachine();
      void p1.then((h) => h.remove());
      void p2.then((h) => h.remove());
      void p3.then((h) => h.remove());
      void p4.then((h) => h.remove());
      void p5.then((h) => h.remove());
    };
  }, [machine]);

  // Ambil lirik otomatis setiap kali lagu berganti
  const currentTrackId = playerState.currentTrack?.id;
  useEffect(() => {
    const track = playerState.currentTrack;
    if (!track) {
      setLyrics(null);
      return;
    }
    let cancelled = false;
    setIsLoadingLyrics(true);
    setLyrics(null);

    const artist = track.artists[0]?.name || '';
    const videoId = track.sourceId || track.id.replace('ytmusic:', '');
    const enabledProviders = libraryRef.current.lyricsProviders
      .filter((p) => p.enabled)
      .map((p) => p.id);

    void MusickBridge.fetchLyrics({
      videoId,
      title: track.title,
      artist,
      durationSec: track.durationSec || 0,
      providers: enabledProviders,
    })
      .then((res) => {
        if (cancelled) return;
        if (res.found && (res.syncedLyrics || res.plainLyrics)) {
          const sourceLabel = res.source || 'LrcLib';
          const parsed = parseClientLrcText(
            res.syncedLyrics || res.plainLyrics || '',
            res.syncedLyrics ? `${sourceLabel} (Tersinkron)` : `${sourceLabel} (Teks)`
          );
          setLyrics(parsed);
        } else {
          setLyrics({ available: false, hasTimestamps: false, lines: [], text: '', source: null });
        }
      })
      .catch(() => {
        if (!cancelled) {
          setLyrics({ available: false, hasTimestamps: false, lines: [], text: '', source: null });
        }
      })
      .finally(() => {
        if (!cancelled) setIsLoadingLyrics(false);
      });

    return () => {
      cancelled = true;
    };
  }, [currentTrackId]);

  const activeLyricIndex = useMemo(() => {
    if (!lyrics?.hasTimestamps || lyrics.lines.length === 0) return -1;
    const posMs = playerState.positionSec * 1000;
    for (let i = lyrics.lines.length - 1; i >= 0; i--) {
      if (posMs >= lyrics.lines[i].startMs) return i;
    }
    return -1;
  }, [lyrics, playerState.positionSec]);

  useEffect(() => {
    if (nowPlayingOpen && npTab === 'lyrics' && activeLyricRef.current) {
      activeLyricRef.current.scrollIntoView({ behavior: 'smooth', block: 'center' });
    }
  }, [activeLyricIndex, nowPlayingOpen, npTab]);

  const runSearch = async (searchQuery: string) => {
    const clean = searchQuery.trim();
    if (!clean) return;
    setQuery(clean);
    setTab('search');
    setCollectionDetail(null);
    setIsSearching(true);
    setErrorMsg(null);
    setLibrary((prev) => ({
      ...prev,
      recentQueries: recordSearchQuery(prev.recentQueries, clean),
    }));
    try {
      const res = await MusickBridge.search({ query: clean });
      setResults([...(res.tracks || [])]);
      setSearchArtists([...(res.artists || [])]);
      setSearchAlbums([...(res.albums || [])]);
    } catch (err: unknown) {
      setErrorMsg(err instanceof Error ? err.message : 'Gagal mencari lagu');
    } finally {
      setIsSearching(false);
    }
  };

  const isTrackOffline = (track: Track): boolean => {
    const vid = track.sourceId || track.id.replace('ytmusic:', '');
    return library.offlineTracks.some((t) => (t.sourceId || t.id.replace('ytmusic:', '')) === vid);
  };

  const handleDownloadOffline = async (track: Track) => {
    const vid = track.sourceId || track.id.replace('ytmusic:', '');
    if (!vid) return;
    setDownloadingIds((prev) => ({ ...prev, [vid]: true }));
    setDownloadProgress((prev) => ({
      ...prev,
      [vid]: { title: track.title, percent: 0, downloadedMb: '0.0', totalMb: '' },
    }));
    try {
      const res = await MusickBridge.downloadTrack({ videoId: vid });
      setLibrary((prev) => ({
        ...prev,
        offlineTracks: upsertOfflineTrack(prev.offlineTracks, track, res.sizeBytes || 0),
      }));
      showToast('Lagu tersimpan offline');
    } catch (err: unknown) {
      showToast(err instanceof Error ? err.message : 'Gagal mengunduh lagu');
    } finally {
      setDownloadingIds((prev) => {
        const next = { ...prev };
        delete next[vid];
        return next;
      });
      setDownloadProgress((prev) => {
        const next = { ...prev };
        delete next[vid];
        return next;
      });
    }
  };

  const handleDeleteOffline = async (track: Track) => {
    const vid = track.sourceId || track.id.replace('ytmusic:', '');
    if (!vid) return;
    await MusickBridge.deleteOfflineTrack({ videoId: vid }).catch(() => {});
    setLibrary((prev) => ({
      ...prev,
      offlineTracks: removeOfflineTrack(prev.offlineTracks, vid),
    }));
    showToast('Dihapus dari penyimpanan offline');
  };

  const handleOpenCollection = async (type: 'artist' | 'album', url: string) => {
    if (!url) return;
    setIsLoadingCollection(true);
    setErrorMsg(null);
    try {
      const detail = await MusickBridge.getCollectionDetail({ type, url });
      setCollectionDetail({
        type,
        title: detail.title,
        subtitle: detail.subtitle,
        coverUrl: detail.coverUrl,
        tracks: [...(detail.tracks || [])],
      });
    } catch (err: unknown) {
      setErrorMsg(err instanceof Error ? err.message : 'Gagal memuat detail');
    } finally {
      setIsLoadingCollection(false);
    }
  };

  const handleSearch = (e: React.FormEvent) => {
    e.preventDefault();
    void runSearch(query);
  };

  const handlePlaySearchTrack = (track: Track) => {
    machine.setQueue([track], 0, 'user_click');
    const videoId = track.sourceId || track.id.replace('ytmusic:', '');
    void MusickBridge.getRelatedTracks({ videoId })
      .then((res) => {
        const upcoming = buildSmartMixQueue({
          clickedTrack: track,
          historyTracks: libraryRef.current.historyTracks,
          likedTracks: libraryRef.current.likedTracks,
          relatedTracks: res?.tracks || [],
        });
        if (upcoming.length > 0) {
          machine.replaceUpcomingQueue(track.id, upcoming);
        }
      })
      .catch(() => {});
  };

  const handlePlayCollection = (tracks: readonly Track[], startIndex = 0) => {
    if (tracks.length === 0) return;
    machine.setQueue(tracks, startIndex, 'user_click');
  };

  const handleSeek = (sec: number) => {
    machine.seek(sec);
    void MusickBridge.seekNative({ positionSec: sec }).catch(() => {});
  };

  const handleToggleLike = (track: Track) => {
    const currentlyLiked = isTrackLiked(library.likedTracks, track);
    setLibrary((prev) => ({
      ...prev,
      likedTracks: toggleLikedTrack(prev.likedTracks, track),
    }));
    showToast(currentlyLiked ? 'Dihapus dari Lagu Disukai' : 'Ditambahkan ke Lagu Disukai');
  };

  const handleCreatePlaylist = (e: React.FormEvent) => {
    e.preventDefault();
    if (!newPlaylistName.trim()) return;
    setLibrary((prev) => ({
      ...prev,
      playlists: createPlaylist(prev.playlists, newPlaylistName),
    }));
    setNewPlaylistName('');
    showToast('Playlist dibuat');
  };

  const handleExportBackup = async () => {
    const json = exportLibraryBackupJson(library);
    try {
      await navigator.clipboard.writeText(json);
      showToast('JSON cadangan disalin ke clipboard');
    } catch {
      const blob = new Blob([json], { type: 'application/json' });
      const url = URL.createObjectURL(blob);
      const a = document.createElement('a');
      a.href = url;
      a.download = `musick-backup-${new Date().toISOString().slice(0, 10)}.json`;
      a.click();
      URL.revokeObjectURL(url);
      showToast('File cadangan JSON diunduh');
    }
  };

  const handleImportJsonText = (raw: string) => {
    if (!raw.trim()) return;
    try {
      const result = importLibraryBackupJson(library, raw);
      setLibrary(result.data);
      setImportText('');
      showToast(`Impor berhasil: ${result.importedLikes} lagu disukai, ${result.importedPlaylists} playlist`);
    } catch {
      showToast('Format JSON cadangan tidak valid');
    }
  };

  const handleImportFile = (e: React.ChangeEvent<HTMLInputElement>) => {
    const file = e.target.files?.[0];
    if (!file) return;
    const reader = new FileReader();
    reader.onload = () => {
      handleImportJsonText(String(reader.result || ''));
    };
    reader.readAsText(file);
    e.target.value = '';
  };

  const selectedPlaylist: LocalPlaylist | undefined = library.playlists.find(
    (p) => p.id === selectedPlaylistId
  );

  const getFallbackCoverUrl = (track: Track): string => {
    const vid = track.sourceId || track.id.replace('ytmusic:', '');
    return vid ? `https://i.ytimg.com/vi/${vid}/hqdefault.jpg` : '';
  };

  const getCoverUrl = (track: Track): string => {
    return track.coverUrl || getFallbackCoverUrl(track);
  };

  const handleCoverError = (e: React.SyntheticEvent<HTMLImageElement>, track: Track) => {
    const img = e.currentTarget;
    if (img.dataset.fallbackApplied === '1') return;
    const fallback = getFallbackCoverUrl(track);
    if (fallback && img.src !== fallback) {
      img.dataset.fallbackApplied = '1';
      img.src = fallback;
    }
  };

  const getDropIndexFromY = (clientY: number): number => {
    const container = dragListRef.current;
    if (!container) return 0;
    const rows = Array.from(container.children) as HTMLElement[];
    for (let i = 0; i < rows.length; i++) {
      const rect = rows[i].getBoundingClientRect();
      if (clientY < rect.top + rect.height / 2) {
        return i;
      }
    }
    return Math.max(0, rows.length - 1);
  };

  const renderTrackRow = (
    track: Track,
    onPlay: () => void,
    extraAction?: React.ReactNode,
    dragConfig?: {
      listKey: 'liked' | 'playlist' | 'queue' | 'offline';
      index: number;
      onCommit: (from: number, to: number) => void;
    }
  ) => {
    const isCurrent = playerState.currentTrack?.id === track.id;
    const liked = isTrackLiked(library.likedTracks, track);
    const offline = isTrackOffline(track);
    const isDraggingThis =
      dragState?.listKey === dragConfig?.listKey && dragState?.fromIndex === dragConfig?.index;
    const isDropBefore =
      dragState &&
      dragConfig &&
      dragState.listKey === dragConfig.listKey &&
      dragState.overIndex === dragConfig.index &&
      dragState.fromIndex > dragConfig.index;
    const isDropAfter =
      dragState &&
      dragConfig &&
      dragState.listKey === dragConfig.listKey &&
      dragState.overIndex === dragConfig.index &&
      dragState.fromIndex < dragConfig.index;

    return (
      <div key={track.id} className="track-swipe-wrap">
        <div className="track-swipe-bg" aria-hidden="true">+ Antrean</div>
        <div
          className={`track-row${isCurrent ? ' is-active' : ''}${isDraggingThis ? ' is-dragging-item' : ''}${isDropBefore ? ' is-drop-before' : ''}${isDropAfter ? ' is-drop-after' : ''}`}
          onTouchStart={(e) => {
            const target = e.target as HTMLElement | null;
            if (target?.closest('.drag-handle-btn')) return;
            rowSwipeRef.current = {
              trackId: track.id,
              startX: e.touches[0]?.clientX ?? 0,
              startY: e.touches[0]?.clientY ?? 0,
              startTime: Date.now(),
              axis: 'none',
              offset: 0,
            };
          }}
          onTouchMove={(e) => {
            const s = rowSwipeRef.current;
            if (!s || s.trackId !== track.id) return;
            const curX = e.touches[0]?.clientX ?? s.startX;
            const curY = e.touches[0]?.clientY ?? s.startY;
            const dx = curX - s.startX;
            const dy = curY - s.startY;

            if (s.axis === 'none') {
              if (Math.abs(dy) > 10 && Math.abs(dy) > Math.abs(dx)) {
                s.axis = 'y';
                return;
              }
              if (dx > 8 && Math.abs(dx) > Math.abs(dy) * 1.05) {
                s.axis = 'x';
              }
            }

            if (s.axis === 'x') {
              const clamped = Math.max(0, dx <= 76 ? dx : 76 + (dx - 76) * 0.25);
              s.offset = Math.min(clamped, 108);
              e.currentTarget.classList.add('is-swiping');
              e.currentTarget.style.transform = `translate3d(${s.offset}px, 0, 0)`;
            }
          }}
          onTouchEnd={(e) => {
            const el = e.currentTarget;
            el.classList.remove('is-swiping');
            el.style.transform = '';
            const s = rowSwipeRef.current;
            rowSwipeRef.current = null;
            if (s && s.trackId === track.id && s.axis === 'x') {
              const elapsed = Math.max(1, Date.now() - s.startTime);
              const velocity = s.offset / elapsed;
              if (s.offset > 52 || velocity > 0.3) {
                machine.addToQueue(track);
                showToast('Ditambahkan ke antrean');
              }
            }
          }}
          onTouchCancel={(e) => {
            e.currentTarget.classList.remove('is-swiping');
            e.currentTarget.style.transform = '';
            rowSwipeRef.current = null;
          }}
        >
        {dragConfig && (
          <button
            type="button"
            className="drag-handle-btn"
            aria-label="Geser urutan lagu"
            onPointerDown={(e) => {
              e.preventDefault();
              e.currentTarget.setPointerCapture(e.pointerId);
              setDragState({
                listKey: dragConfig.listKey,
                fromIndex: dragConfig.index,
                overIndex: dragConfig.index,
              });
            }}
            onPointerMove={(e) => {
              if (!dragState || dragState.listKey !== dragConfig.listKey) return;
              const nextOver = getDropIndexFromY(e.clientY);
              if (nextOver !== dragState.overIndex) {
                setDragState((prev) => (prev ? { ...prev, overIndex: nextOver } : null));
              }
            }}
            onPointerUp={() => {
              if (dragState && dragState.listKey === dragConfig.listKey) {
                dragConfig.onCommit(dragState.fromIndex, dragState.overIndex);
              }
              setDragState(null);
            }}
            onPointerCancel={() => setDragState(null)}
          >
            ⋮⋮
          </button>
        )}
        <button type="button" className="mobile-track-btn" onClick={onPlay}>
          {getCoverUrl(track) ? (
            <img
              src={getCoverUrl(track)}
              alt=""
              width={46}
              height={46}
              onError={(e) => handleCoverError(e, track)}
              style={{ borderRadius: '8px', objectFit: 'cover', flexShrink: 0 }}
            />
          ) : (
            <div
              style={{
                width: 46,
                height: 46,
                borderRadius: '8px',
                background: 'var(--bg-elevated)',
                flexShrink: 0,
              }}
            />
          )}
          <div style={{ minWidth: 0, flex: 1 }}>
            <div
              style={{
                fontSize: '14px',
                fontWeight: 600,
                color: isCurrent ? 'var(--accent-text)' : 'var(--text-primary)',
                whiteSpace: 'nowrap',
                overflow: 'hidden',
                textOverflow: 'ellipsis',
              }}
            >
              {track.title}
            </div>
            <div
              style={{
                fontSize: '12px',
                color: 'var(--text-secondary)',
                whiteSpace: 'nowrap',
                overflow: 'hidden',
                textOverflow: 'ellipsis',
              }}
            >
              {track.artists.map((a) => a.name).join(', ')}
              {track.durationSec > 0 ? ` · ${formatTime(track.durationSec)}` : ''}
              {offline && <span className="offline-badge">Offline</span>}
            </div>
          </div>
        </button>
        <button
          type="button"
          className={`icon-btn${liked ? ' is-liked' : ''}`}
          onClick={() => handleToggleLike(track)}
          aria-label={liked ? 'Hapus dari Lagu Disukai' : 'Sukai lagu'}
        >
          {liked ? '♥' : '♡'}
        </button>
        {extraAction ?? (
          <button
            type="button"
            className="icon-btn"
            onClick={(e) => {
              const rect = e.currentTarget.getBoundingClientRect();
              const top = Math.min(window.innerHeight - 216, rect.bottom + 4);
              const right = Math.max(12, window.innerWidth - rect.right);
              setTrackMenu({ track, top, right });
            }}
            aria-label="Menu lagu"
          >
            ⋮
          </button>
        )}
        </div>
      </div>
    );
  };

  const currentTrack = playerState.currentTrack;
  const currentDuration = playerState.durationSec || currentTrack?.durationSec || 0;
  const progressPct = currentDuration > 0 ? Math.min(100, (playerState.positionSec / currentDuration) * 100) : 0;

  return (
    <div className="mobile-shell">
      <header className="mobile-header">
        <div className="mobile-brand">
          <img src={logoImg} alt="Musick" />
          <span>Musick Mobile</span>
        </div>
        <div style={{ display: 'flex', alignItems: 'center', gap: '8px' }}>
          <button
            type="button"
            className="pill-btn"
            onClick={() => setLibrary((prev) => ({ ...prev, theme: prev.theme === 'dark' ? 'light' : 'dark' }))}
          >
            {library.theme === 'dark' ? 'Terang' : 'Gelap'}
          </button>
          <button
            type="button"
            className="icon-btn"
            aria-label="Pengaturan dan Cadangan"
            onClick={() => setSettingsOpen(true)}
          >
            <svg width="20" height="20" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round" aria-hidden="true">
              <circle cx="12" cy="12" r="3" />
              <path d="M19.4 15a1.65 1.65 0 0 0 .33 1.82l.06.06a2 2 0 1 1-2.83 2.83l-.06-.06a1.65 1.65 0 0 0-1.82-.33 1.65 1.65 0 0 0-1 1.51V21a2 2 0 1 1-4 0v-.09A1.65 1.65 0 0 0 9 19.4a1.65 1.65 0 0 0-1.82.33l-.06.06a2 2 0 1 1-2.83-2.83l.06-.06a1.65 1.65 0 0 0 .33-1.82 1.65 1.65 0 0 0-1.51-1H3a2 2 0 1 1 0-4h.09A1.65 1.65 0 0 0 4.6 9a1.65 1.65 0 0 0-.33-1.82l-.06-.06a2 2 0 1 1 2.83-2.83l.06.06a1.65 1.65 0 0 0 1.82.33H9a1.65 1.65 0 0 0 1-1.51V3a2 2 0 1 1 4 0v.09a1.65 1.65 0 0 0 1 1.51 1.65 1.65 0 0 0 1.82-.33l.06-.06a2 2 0 1 1 2.83 2.83l-.06.06a1.65 1.65 0 0 0-.33 1.82V9a1.65 1.65 0 0 0 1.51 1H21a2 2 0 1 1 0 4h-.09a1.65 1.65 0 0 0-1.51 1z" />
            </svg>
          </button>
        </div>
      </header>

      <main className="mobile-main">
        {tab === 'home' && (
          <div>
            <div className="card-box">
              <h2 className="section-heading">Selamat Datang di Musick</h2>
              <p className="section-sub" style={{ marginBottom: '12px' }}>
                Pemutar audio latar belakang aktif dengan kontrol layar kunci, lirik sinkron, dan koleksi lokal.
              </p>
              <div style={{ display: 'flex', gap: '8px', flexWrap: 'wrap' }}>
                <button type="button" className="pill-btn is-accent" onClick={() => setTab('search')}>
                  Cari Lagu
                </button>
                {library.likedTracks.length > 0 && (
                  <button
                    type="button"
                    className="pill-btn"
                    onClick={() => handlePlayCollection(library.likedTracks, 0)}
                  >
                    Putar Lagu Disukai ({library.likedTracks.length})
                  </button>
                )}
              </div>
            </div>

            {library.recentQueries.length > 0 && (
              <div style={{ marginBottom: '16px' }}>
                <h3 className="section-heading" style={{ fontSize: '15px' }}>Pencarian Terakhir</h3>
                <div className="chip-row">
                  {library.recentQueries.map((q) => (
                    <button key={q} type="button" className="chip-btn" onClick={() => void runSearch(q)}>
                      {q}
                    </button>
                  ))}
                </div>
              </div>
            )}

            <div>
              <h3 className="section-heading" style={{ fontSize: '15px' }}>Baru Diputar</h3>
              {library.historyTracks.length === 0 ? (
                <div className="card-box">
                  <p className="section-sub">
                    Belum ada riwayat putar. Buka tab <strong>Cari</strong> untuk memutar lagu pertamamu.
                  </p>
                </div>
              ) : (
                <div style={{ display: 'flex', flexDirection: 'column', gap: '2px' }}>
                  {library.historyTracks.slice(0, 15).map((track) =>
                    renderTrackRow(track, () => handlePlaySearchTrack(track))
                  )}
                </div>
              )}
            </div>
          </div>
        )}

        {tab === 'search' && (
          <div>
            <form onSubmit={handleSearch} className="mobile-search-form">
              <input
                type="search"
                className="mobile-search-input"
                value={query}
                onChange={(e) => setQuery(e.target.value)}
                placeholder="Mau putar apa hari ini?"
                aria-label="Cari lagu"
              />
              <button type="submit" className="pill-btn is-accent" style={{ minHeight: '46px' }}>
                Cari
              </button>
            </form>

            {errorMsg && (
              <div
                role="alert"
                style={{
                  padding: '12px',
                  borderRadius: '10px',
                  background: 'var(--danger-bg)',
                  color: 'var(--danger)',
                  fontSize: '13px',
                  marginBottom: '12px',
                }}
              >
                {errorMsg}
              </div>
            )}

            {isSearching && (
              <div role="status" style={{ padding: '12px 4px', color: 'var(--text-secondary)', fontSize: '13px' }}>
                Mencari...
              </div>
            )}

            {isLoadingCollection && (
              <div role="status" style={{ padding: '12px 4px', color: 'var(--text-secondary)', fontSize: '13px' }}>
                Memuat daftar lagu...
              </div>
            )}

            {collectionDetail && !isLoadingCollection && (
              <div>
                <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between', marginBottom: '12px' }}>
                  <button type="button" className="pill-btn" onClick={() => setCollectionDetail(null)}>
                    ← Kembali
                  </button>
                  {collectionDetail.tracks.length > 0 && (
                    <button
                      type="button"
                      className="pill-btn is-accent"
                      onClick={() => handlePlayCollection(collectionDetail.tracks, 0)}
                    >
                      Putar Semua
                    </button>
                  )}
                </div>
                <div className="card-box" style={{ display: 'flex', alignItems: 'center', gap: '12px' }}>
                  {collectionDetail.coverUrl && (
                    <img
                      src={collectionDetail.coverUrl}
                      alt={collectionDetail.title}
                      width={64}
                      height={64}
                      style={{ borderRadius: collectionDetail.type === 'artist' ? '999px' : '10px', objectFit: 'cover', flexShrink: 0 }}
                    />
                  )}
                  <div style={{ minWidth: 0, flex: 1 }}>
                    <div style={{ fontSize: '16px', fontWeight: 700, color: 'var(--text-primary)' }}>
                      {collectionDetail.title}
                    </div>
                    {collectionDetail.subtitle && (
                      <div style={{ fontSize: '12.5px', color: 'var(--text-secondary)', whiteSpace: 'nowrap', overflow: 'hidden', textOverflow: 'ellipsis' }}>
                        {collectionDetail.subtitle}
                      </div>
                    )}
                  </div>
                </div>
                <div style={{ display: 'flex', flexDirection: 'column', gap: '2px' }}>
                  {collectionDetail.tracks.map((track, idx) =>
                    renderTrackRow(track, () => handlePlayCollection(collectionDetail.tracks, idx))
                  )}
                </div>
              </div>
            )}

            {!collectionDetail && !isSearching && (results.length > 0 || searchArtists.length > 0 || searchAlbums.length > 0) && (
              <>
                <div className="segmented-bar">
                  {(
                    [
                      { id: 'songs', label: `Lagu (${results.length})` },
                      { id: 'artists', label: `Artis (${searchArtists.length})` },
                      { id: 'albums', label: `Album (${searchAlbums.length})` },
                    ] as const
                  ).map((item) => (
                    <button
                      key={item.id}
                      type="button"
                      className={`segmented-btn${searchTab === item.id ? ' is-active' : ''}`}
                      onClick={() => setSearchTab(item.id)}
                    >
                      {item.label}
                    </button>
                  ))}
                </div>

                {searchTab === 'songs' && (
                  <div style={{ display: 'flex', flexDirection: 'column', gap: '2px' }}>
                    {results.map((track) => renderTrackRow(track, () => handlePlaySearchTrack(track)))}
                  </div>
                )}

                {searchTab === 'artists' && (
                  <div style={{ display: 'flex', flexDirection: 'column', gap: '8px' }}>
                    {searchArtists.length === 0 ? (
                      <p className="section-sub" style={{ textAlign: 'center', padding: '18px 0' }}>
                        Artis tidak ditemukan.
                      </p>
                    ) : (
                      searchArtists.map((artist) => (
                        <button
                          key={artist.id}
                          type="button"
                          className="card-box"
                          style={{ display: 'flex', alignItems: 'center', gap: '12px', textAlign: 'left', marginBottom: 0, width: '100%' }}
                          onClick={() => void handleOpenCollection('artist', artist.sourceId || artist.id)}
                        >
                          {artist.imageUrl ? (
                            <img
                              src={artist.imageUrl}
                              alt={artist.name}
                              width={50}
                              height={50}
                              style={{ borderRadius: '999px', objectFit: 'cover', flexShrink: 0 }}
                            />
                          ) : (
                            <div style={{ width: 50, height: 50, borderRadius: '999px', background: 'var(--bg-elevated)', flexShrink: 0 }} />
                          )}
                          <div style={{ minWidth: 0, flex: 1 }}>
                            <div style={{ fontSize: '15px', fontWeight: 700, color: 'var(--text-primary)' }}>{artist.name}</div>
                            <div style={{ fontSize: '12px', color: 'var(--text-secondary)' }}>Artis</div>
                          </div>
                        </button>
                      ))
                    )}
                  </div>
                )}

                {searchTab === 'albums' && (
                  <div style={{ display: 'flex', flexDirection: 'column', gap: '8px' }}>
                    {searchAlbums.length === 0 ? (
                      <p className="section-sub" style={{ textAlign: 'center', padding: '18px 0' }}>
                        Album tidak ditemukan.
                      </p>
                    ) : (
                      searchAlbums.map((album) => (
                        <button
                          key={album.id}
                          type="button"
                          className="card-box"
                          style={{ display: 'flex', alignItems: 'center', gap: '12px', textAlign: 'left', marginBottom: 0, width: '100%' }}
                          onClick={() => void handleOpenCollection('album', album.sourceId || album.id)}
                        >
                          {album.coverUrl ? (
                            <img
                              src={album.coverUrl}
                              alt={album.title}
                              width={50}
                              height={50}
                              style={{ borderRadius: '8px', objectFit: 'cover', flexShrink: 0 }}
                            />
                          ) : (
                            <div style={{ width: 50, height: 50, borderRadius: '8px', background: 'var(--bg-elevated)', flexShrink: 0 }} />
                          )}
                          <div style={{ minWidth: 0, flex: 1 }}>
                            <div style={{ fontSize: '14.5px', fontWeight: 700, color: 'var(--text-primary)', whiteSpace: 'nowrap', overflow: 'hidden', textOverflow: 'ellipsis' }}>
                              {album.title}
                            </div>
                            <div style={{ fontSize: '12px', color: 'var(--text-secondary)', whiteSpace: 'nowrap', overflow: 'hidden', textOverflow: 'ellipsis' }}>
                              {album.artists.map((a) => a.name).join(', ') || 'Album'}
                            </div>
                          </div>
                        </button>
                      ))
                    )}
                  </div>
                )}
              </>
            )}

            {!collectionDetail && !isSearching && results.length === 0 && searchArtists.length === 0 && searchAlbums.length === 0 && !errorMsg && (
              <div>
                <p className="section-sub" style={{ textAlign: 'center', padding: '18px 8px 14px' }}>
                  Ketik judul lagu, nama artis, atau album lalu tekan Cari.
                </p>
                {library.recentQueries.length > 0 && (
                  <div className="chip-row" style={{ justifyContent: 'center' }}>
                    {library.recentQueries.slice(0, 6).map((q) => (
                      <button key={q} type="button" className="chip-btn" onClick={() => void runSearch(q)}>
                        {q}
                      </button>
                    ))}
                  </div>
                )}
              </div>
            )}
          </div>
        )}

        {tab === 'library' && (
          <div>
            <div className="segmented-bar">
              {(
                [
                  { id: 'liked', label: `Disukai (${library.likedTracks.length})` },
                  { id: 'playlists', label: `Playlist (${library.playlists.length})` },
                  { id: 'offline', label: `Offline (${library.offlineTracks.length})` },
                ] as const
              ).map((item) => (
                <button
                  key={item.id}
                  type="button"
                  className={`segmented-btn${libTab === item.id ? ' is-active' : ''}`}
                  onClick={() => {
                    setLibTab(item.id);
                    setSelectedPlaylistId(null);
                  }}
                >
                  {item.label}
                </button>
              ))}
            </div>

            {libTab === 'offline' && (
              <div>
                {library.offlineTracks.length === 0 ? (
                  <div className="card-box">
                    <p className="section-sub">
                      Belum ada lagu yang disimpan offline. Ketuk tombol <strong>⋮ → Simpan Offline</strong> pada lagu mana saja untuk memutarnya tanpa internet.
                    </p>
                  </div>
                ) : (
                  <>
                    <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between', marginBottom: '12px' }}>
                      <button
                        type="button"
                        className="pill-btn is-accent"
                        onClick={() => handlePlayCollection(library.offlineTracks, 0)}
                      >
                        Putar Semua
                      </button>
                      <span className="section-sub tabular-nums">
                        {(library.offlineTracks.reduce((acc, t) => acc + (t.sizeBytes || 0), 0) / (1024 * 1024)).toFixed(1)} MB
                      </span>
                    </div>
                    <div ref={dragListRef}>
                      {library.offlineTracks.map((track, idx) =>
                        renderTrackRow(
                          track,
                          () => handlePlayCollection(library.offlineTracks, idx),
                          <button
                            type="button"
                            className="icon-btn"
                            aria-label="Hapus file offline"
                            onClick={() => void handleDeleteOffline(track)}
                          >
                            ✕
                          </button>,
                          {
                            listKey: 'offline',
                            index: idx,
                            onCommit: (from, to) => {
                              if (from === to) return;
                              setLibrary((prev) => ({
                                ...prev,
                                offlineTracks: reorderItems(prev.offlineTracks, from, to),
                              }));
                            },
                          }
                        )
                      )}
                    </div>
                  </>
                )}
              </div>
            )}

            {libTab === 'liked' && (
              <div>
                {library.likedTracks.length === 0 ? (
                  <div className="card-box">
                    <p className="section-sub">
                      Belum ada lagu yang disukai. Ketuk ikon <strong>♡</strong> pada lagu mana saja untuk menyimpannya di sini.
                    </p>
                  </div>
                ) : (
                  <>
                    <div style={{ display: 'flex', gap: '8px', marginBottom: '12px' }}>
                      <button
                        type="button"
                        className="pill-btn is-accent"
                        onClick={() => handlePlayCollection(library.likedTracks, 0)}
                      >
                        Putar Semua
                      </button>
                    </div>
                    <div ref={dragListRef}>
                      {library.likedTracks.map((track, idx) =>
                        renderTrackRow(track, () => handlePlayCollection(library.likedTracks, idx), undefined, {
                          listKey: 'liked',
                          index: idx,
                          onCommit: (from, to) => {
                            if (from === to) return;
                            setLibrary((prev) => ({
                              ...prev,
                              likedTracks: reorderItems(prev.likedTracks, from, to),
                            }));
                          },
                        })
                      )}
                    </div>
                  </>
                )}
              </div>
            )}

            {libTab === 'playlists' && !selectedPlaylist && (
              <div>
                <form onSubmit={handleCreatePlaylist} className="mobile-search-form">
                  <input
                    type="text"
                    className="mobile-search-input"
                    value={newPlaylistName}
                    onChange={(e) => setNewPlaylistName(e.target.value)}
                    placeholder="Nama playlist baru..."
                    aria-label="Nama playlist baru"
                  />
                  <button type="submit" className="pill-btn is-accent" style={{ minHeight: '46px' }}>
                    Buat
                  </button>
                </form>

                {library.playlists.length === 0 ? (
                  <div className="card-box">
                    <p className="section-sub">Belum ada playlist lokal. Buat playlist baru di atas.</p>
                  </div>
                ) : (
                  library.playlists.map((pl) => (
                    <div key={pl.id} className="card-box" style={{ display: 'flex', alignItems: 'center', gap: '10px' }}>
                      <button
                        type="button"
                        onClick={() => setSelectedPlaylistId(pl.id)}
                        style={{
                          flex: 1,
                          minWidth: 0,
                          textAlign: 'left',
                          border: 'none',
                          background: 'transparent',
                          color: 'var(--text-primary)',
                        }}
                      >
                        <div style={{ fontSize: '15px', fontWeight: 700 }}>{pl.name}</div>
                        <div style={{ fontSize: '12.5px', color: 'var(--text-secondary)' }}>
                          {pl.tracks.length} lagu
                        </div>
                      </button>
                      <button
                        type="button"
                        className="icon-btn"
                        aria-label="Hapus playlist"
                        onClick={() => {
                          setLibrary((prev) => ({
                            ...prev,
                            playlists: deletePlaylist(prev.playlists, pl.id),
                          }));
                          showToast('Playlist dihapus');
                        }}
                      >
                        ✕
                      </button>
                    </div>
                  ))
                )}
              </div>
            )}

            {libTab === 'playlists' && selectedPlaylist && (
              <div>
                <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between', marginBottom: '12px' }}>
                  <button type="button" className="pill-btn" onClick={() => setSelectedPlaylistId(null)}>
                    ← Kembali
                  </button>
                  {selectedPlaylist.tracks.length > 0 && (
                    <button
                      type="button"
                      className="pill-btn is-accent"
                      onClick={() => handlePlayCollection(selectedPlaylist.tracks, 0)}
                    >
                      Putar Semua
                    </button>
                  )}
                </div>
                <h2 className="section-heading">{selectedPlaylist.name}</h2>
                {selectedPlaylist.tracks.length === 0 ? (
                  <div className="card-box">
                    <p className="section-sub">
                      Playlist ini masih kosong. Ketuk tombol <strong>＋</strong> di hasil pencarian untuk menambahkan lagu.
                    </p>
                  </div>
                ) : (
                  <div ref={dragListRef}>
                    {selectedPlaylist.tracks.map((track, idx) =>
                      renderTrackRow(
                        track,
                        () => handlePlayCollection(selectedPlaylist.tracks, idx),
                        <button
                          type="button"
                          className="icon-btn"
                          aria-label="Hapus dari playlist"
                          onClick={() => {
                            setLibrary((prev) => ({
                              ...prev,
                              playlists: removeTrackFromPlaylist(prev.playlists, selectedPlaylist.id, track),
                            }));
                            showToast('Dihapus dari playlist');
                          }}
                        >
                          ✕
                        </button>,
                        {
                          listKey: 'playlist',
                          index: idx,
                          onCommit: (from, to) => {
                            if (from === to) return;
                            setLibrary((prev) => ({
                              ...prev,
                              playlists: reorderPlaylistTracks(prev.playlists, selectedPlaylist.id, from, to),
                            }));
                          },
                        }
                      )
                    )}
                  </div>
                )}
              </div>
            )}

          </div>
        )}
      </main>

      {settingsOpen && (
        <div
          className="now-playing-overlay is-open"
          role="dialog"
          aria-label="Pengaturan dan Cadangan"
          style={{ gridTemplateRows: 'auto 1fr', zIndex: 55 }}
        >
          <div className="np-header" style={{ borderBottom: '1px solid var(--border-subtle)', background: 'var(--bg-surface)' }}>
            <button type="button" className="pill-btn" onClick={() => setSettingsOpen(false)}>
              ← Kembali
            </button>
            <span style={{ fontSize: '14px', fontWeight: 700, color: 'var(--text-primary)' }}>
              Pengaturan &amp; Cadangan
            </span>
            <div style={{ width: '76px' }} />
          </div>
          <div className="np-body" style={{ paddingTop: '14px' }}>
                <div className="card-box">
                  <h3 className="section-heading" style={{ fontSize: '15px' }}>Prioritas Penyedia Lirik</h3>
                  <p className="section-sub" style={{ marginBottom: '12px' }}>
                    Urutan pencarian lirik otomatis dari atas ke bawah.
                  </p>
                  <div style={{ display: 'flex', flexDirection: 'column', gap: '8px' }}>
                    {library.lyricsProviders.map((prov, idx) => (
                      <div
                        key={prov.id}
                        style={{
                          display: 'flex',
                          alignItems: 'center',
                          gap: '8px',
                          padding: '8px 10px',
                          borderRadius: '10px',
                          background: 'var(--bg-elevated)',
                        }}
                      >
                        <div style={{ minWidth: 0, flex: 1 }}>
                          <div style={{ fontSize: '13.5px', fontWeight: 700, color: 'var(--text-primary)' }}>
                            {idx + 1}. {prov.label}
                          </div>
                          <div style={{ fontSize: '11.5px', color: 'var(--text-secondary)' }}>
                            {prov.description}
                          </div>
                        </div>
                        <button
                          type="button"
                          className="icon-btn"
                          style={{ minWidth: '34px', minHeight: '34px', fontSize: '14px' }}
                          disabled={idx === 0}
                          aria-label="Naikkan prioritas"
                          onClick={() => {
                            setLibrary((prev) => ({
                              ...prev,
                              lyricsProviders: reorderItems(prev.lyricsProviders, idx, idx - 1),
                            }));
                          }}
                        >
                          ↑
                        </button>
                        <button
                          type="button"
                          className="icon-btn"
                          style={{ minWidth: '34px', minHeight: '34px', fontSize: '14px' }}
                          disabled={idx === library.lyricsProviders.length - 1}
                          aria-label="Turunkan prioritas"
                          onClick={() => {
                            setLibrary((prev) => ({
                              ...prev,
                              lyricsProviders: reorderItems(prev.lyricsProviders, idx, idx + 1),
                            }));
                          }}
                        >
                          ↓
                        </button>
                        <button
                          type="button"
                          className={`pill-btn${prov.enabled ? ' is-accent' : ''}`}
                          style={{ minHeight: '32px', padding: '0 10px', fontSize: '11.5px' }}
                          onClick={() => {
                            setLibrary((prev) => ({
                              ...prev,
                              lyricsProviders: prev.lyricsProviders.map((p) =>
                                p.id === prov.id ? { ...p, enabled: !p.enabled } : p
                              ),
                            }));
                          }}
                        >
                          {prov.enabled ? 'Aktif' : 'Mati'}
                        </button>
                      </div>
                    ))}
                  </div>
                </div>

                <div className="card-box">
                  <h3 className="section-heading" style={{ fontSize: '15px' }}>Ekspor Cadangan JSON</h3>
                  <p className="section-sub" style={{ marginBottom: '12px' }}>
                    Simpan Lagu Disukai, Playlist, dan Riwayat ke format JSON (kompatibel dengan versi desktop).
                  </p>
                  <button type="button" className="pill-btn is-accent" onClick={() => void handleExportBackup()}>
                    Salin / Ekspor JSON
                  </button>
                </div>

                <div className="card-box">
                  <h3 className="section-heading" style={{ fontSize: '15px' }}>Impor Cadangan JSON</h3>
                  <p className="section-sub" style={{ marginBottom: '10px' }}>
                    Pilih file <code>.json</code> dari versi desktop atau tempel isi JSON di bawah ini.
                  </p>
                  <label className="pill-btn" style={{ marginBottom: '10px' }}>
                    Pilih File JSON
                    <input
                      type="file"
                      accept=".json,application/json"
                      onChange={handleImportFile}
                      style={{ display: 'none' }}
                    />
                  </label>
                  <textarea
                    value={importText}
                    onChange={(e) => setImportText(e.target.value)}
                    placeholder="Atau tempel teks JSON cadangan di sini..."
                    rows={4}
                    style={{
                      width: '100%',
                      padding: '10px',
                      borderRadius: '10px',
                      border: '1px solid var(--border-strong)',
                      background: 'var(--bg-elevated)',
                      color: 'var(--text-primary)',
                      fontFamily: 'inherit',
                      fontSize: '13px',
                      marginBottom: '10px',
                    }}
                  />
                  <button
                    type="button"
                    className="pill-btn is-accent"
                    onClick={() => handleImportJsonText(importText)}
                  >
                    Impor Teks JSON
                  </button>
                </div>
              </div>
        </div>
      )}

      {Object.entries(downloadProgress).map(([vid, info]) => (
        <div key={vid} className="download-banner" role="status">
          <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', gap: '8px', fontSize: '12.5px', fontWeight: 600 }}>
            <span style={{ whiteSpace: 'nowrap', overflow: 'hidden', textOverflow: 'ellipsis', flex: 1 }}>
              Mengunduh: {info.title}
            </span>
            <span className="tabular-nums" style={{ color: 'var(--accent-text)', flexShrink: 0 }}>
              {info.totalMb ? `${info.downloadedMb}/${info.totalMb} MB (${info.percent}%)` : `${info.downloadedMb} MB`}
            </span>
          </div>
          <div className="download-bar-track">
            <div className="download-bar-fill" style={{ width: `${Math.max(4, info.percent)}%` }} />
          </div>
        </div>
      ))}

      {currentTrack && (
        <div
          className="mobile-mini-player"
          onTouchStart={(e) => {
            miniTouchStartY.current = e.touches[0]?.clientY ?? null;
            miniTouchStartTime.current = Date.now();
          }}
          onTouchMove={(e) => {
            if (miniTouchStartY.current === null || !npOverlayRef.current) return;
            const currentY = e.touches[0]?.clientY ?? miniTouchStartY.current;
            const deltaY = currentY - miniTouchStartY.current;
            if (deltaY < -8) {
              const h = window.innerHeight || 720;
              const offset = Math.max(0, h + deltaY);
              npOverlayRef.current.classList.add('is-dragging');
              npOverlayRef.current.style.transform = `translate3d(0, ${offset}px, 0)`;
            }
          }}
          onTouchEnd={(e) => {
            if (miniTouchStartY.current === null) return;
            const endY = e.changedTouches[0]?.clientY ?? miniTouchStartY.current;
            const deltaY = endY - miniTouchStartY.current;
            const elapsed = Math.max(1, Date.now() - miniTouchStartTime.current);
            const velocity = deltaY / elapsed;
            miniTouchStartY.current = null;

            if (npOverlayRef.current) {
              npOverlayRef.current.classList.remove('is-dragging');
              npOverlayRef.current.style.transform = '';
            }
            if (deltaY < -45 || velocity < -0.35) {
              setNowPlayingOpen(true);
            }
          }}
          onTouchCancel={() => {
            miniTouchStartY.current = null;
            if (npOverlayRef.current) {
              npOverlayRef.current.classList.remove('is-dragging');
              npOverlayRef.current.style.transform = '';
            }
          }}
        >
          <div className="mini-progress-track">
            <div className="mini-progress-fill" style={{ width: `${progressPct}%` }} />
          </div>
          <button
            type="button"
            onClick={() => setNowPlayingOpen(true)}
            style={{
              display: 'flex',
              alignItems: 'center',
              gap: '10px',
              minWidth: 0,
              flex: 1,
              border: 'none',
              background: 'transparent',
              color: 'var(--text-primary)',
              textAlign: 'left',
            }}
          >
            {getCoverUrl(currentTrack) && (
              <img
                src={getCoverUrl(currentTrack)}
                alt=""
                width={40}
                height={40}
                onError={(e) => handleCoverError(e, currentTrack)}
                style={{ borderRadius: '8px', objectFit: 'cover', flexShrink: 0 }}
              />
            )}
            <div style={{ minWidth: 0, flex: 1 }}>
              <div style={{ fontSize: '13.5px', fontWeight: 700, whiteSpace: 'nowrap', overflow: 'hidden', textOverflow: 'ellipsis' }}>
                {currentTrack.title}
              </div>
              <div style={{ fontSize: '11.5px', color: 'var(--text-secondary)', whiteSpace: 'nowrap', overflow: 'hidden', textOverflow: 'ellipsis' }}>
                {playerState.status === 'loading'
                  ? 'Memuat audio...'
                  : currentTrack.artists.map((a) => a.name).join(', ')}
              </div>
            </div>
          </button>
          <button
            type="button"
            className={`icon-btn${isTrackLiked(library.likedTracks, currentTrack) ? ' is-liked' : ''}`}
            onClick={() => handleToggleLike(currentTrack)}
            aria-label="Sukai lagu"
          >
            {isTrackLiked(library.likedTracks, currentTrack) ? '♥' : '♡'}
          </button>
          <button
            type="button"
            className="mobile-play-btn"
            onClick={() => machine.togglePlay()}
            aria-label={playerState.status === 'playing' ? 'Jeda' : 'Putar'}
          >
            {playerState.status === 'loading' ? '…' : playerState.status === 'playing' ? '❚❚' : '▶'}
          </button>
        </div>
      )}

      <nav className="mobile-bottom-nav" aria-label="Navigasi Utama">
        {(
          [
            { id: 'home', label: 'Beranda' },
            { id: 'search', label: 'Cari' },
            { id: 'library', label: 'Koleksi' },
          ] as const
        ).map((item) => (
          <button
            key={item.id}
            type="button"
            className={`mobile-nav-tab${tab === item.id ? ' is-active' : ''}`}
            onClick={() => setTab(item.id)}
          >
            {item.label}
          </button>
        ))}
      </nav>

      {currentTrack && (
        <div
          ref={npOverlayRef}
          className={`now-playing-overlay${nowPlayingOpen ? ' is-open' : ''}`}
          role="dialog"
          aria-label="Sedang Diputar"
          aria-hidden={!nowPlayingOpen}
          onTouchStart={(e) => {
            if (!nowPlayingOpen) return;
            const target = e.target as HTMLElement | null;
            if (target && target.tagName === 'INPUT') {
              npTouchStartY.current = null;
              return;
            }
            npFromHeaderRef.current = Boolean(
              target?.closest('.np-drag-handle, .np-header, .segmented-bar')
            );
            npTouchStartY.current = e.touches[0]?.clientY ?? null;
            npTouchStartTime.current = Date.now();
            npDraggingRef.current = false;
          }}
          onTouchMove={(e) => {
            if (!nowPlayingOpen || npTouchStartY.current === null || !npOverlayRef.current) return;
            const currentY = e.touches[0]?.clientY ?? npTouchStartY.current;
            const deltaY = currentY - npTouchStartY.current;
            const atTop = !npBodyRef.current || npBodyRef.current.scrollTop <= 2;
            if (deltaY > 6 && (npFromHeaderRef.current || npTab === 'player' || atTop)) {
              npDraggingRef.current = true;
              npOverlayRef.current.classList.add('is-dragging');
              npOverlayRef.current.style.transform = `translate3d(0, ${deltaY}px, 0)`;
              const fade = Math.max(0.55, 1 - deltaY / 600);
              npOverlayRef.current.style.opacity = String(fade);
            }
          }}
          onTouchEnd={(e) => {
            if (!nowPlayingOpen || npTouchStartY.current === null) return;
            const endY = e.changedTouches[0]?.clientY ?? npTouchStartY.current;
            const deltaY = endY - npTouchStartY.current;
            const elapsed = Math.max(1, Date.now() - npTouchStartTime.current);
            const velocity = deltaY / elapsed;
            const wasDragging = npDraggingRef.current;
            npTouchStartY.current = null;
            npDraggingRef.current = false;
            npFromHeaderRef.current = false;

            if (npOverlayRef.current) {
              npOverlayRef.current.classList.remove('is-dragging');
              npOverlayRef.current.style.transform = '';
              npOverlayRef.current.style.opacity = '';
            }
            if (wasDragging && (deltaY > 85 || velocity > 0.35)) {
              setNowPlayingOpen(false);
            }
          }}
          onTouchCancel={() => {
            npTouchStartY.current = null;
            npDraggingRef.current = false;
            npFromHeaderRef.current = false;
            if (npOverlayRef.current) {
              npOverlayRef.current.classList.remove('is-dragging');
              npOverlayRef.current.style.transform = '';
              npOverlayRef.current.style.opacity = '';
            }
          }}
        >
          <div className="np-drag-handle" aria-hidden="true" />
          <div className="np-header">
            <button type="button" className="icon-btn" onClick={() => setNowPlayingOpen(false)} aria-label="Tutup">
              ⌄
            </button>
            <span style={{ fontSize: '12px', fontWeight: 700, letterSpacing: '0.08em', color: 'var(--text-secondary)' }}>
              SEDANG DIPUTAR
            </span>
            <button
              type="button"
              className="icon-btn"
              onClick={() => setPlaylistPickerTrack(currentTrack)}
              aria-label="Tambah ke playlist"
            >
              ＋
            </button>
          </div>

          <div style={{ padding: '0 20px 8px' }}>
            <div className="segmented-bar" style={{ marginBottom: 0 }}>
              {(
                [
                  { id: 'player', label: 'Pemutar' },
                  { id: 'lyrics', label: 'Lirik' },
                  { id: 'queue', label: `Antrean (${playerState.queue.length})` },
                ] as const
              ).map((item) => (
                <button
                  key={item.id}
                  type="button"
                  className={`segmented-btn${npTab === item.id ? ' is-active' : ''}`}
                  onClick={() => setNpTab(item.id)}
                >
                  {item.label}
                </button>
              ))}
            </div>
          </div>

          <div className="np-body" ref={npBodyRef}>
            {npTab === 'player' && (
              <div style={{ display: 'flex', flexDirection: 'column', flex: 1, justifyContent: 'space-between' }}>
                <div className="np-cover-wrap">
                  {getCoverUrl(currentTrack) && (
                    <img
                      src={getCoverUrl(currentTrack)}
                      alt={currentTrack.title}
                      onError={(e) => handleCoverError(e, currentTrack)}
                    />
                  )}
                </div>

                <div>
                  <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between', gap: '12px', marginBottom: '12px' }}>
                    <div style={{ minWidth: 0, flex: 1 }}>
                      <div style={{ fontSize: '20px', fontWeight: 800, letterSpacing: '-0.02em', whiteSpace: 'nowrap', overflow: 'hidden', textOverflow: 'ellipsis' }}>
                        {currentTrack.title}
                      </div>
                      <div style={{ fontSize: '14px', color: 'var(--text-secondary)', whiteSpace: 'nowrap', overflow: 'hidden', textOverflow: 'ellipsis' }}>
                        {currentTrack.artists.map((a) => a.name).join(', ')}
                      </div>
                    </div>
                    <button
                      type="button"
                      className={`icon-btn${isTrackLiked(library.likedTracks, currentTrack) ? ' is-liked' : ''}`}
                      onClick={() => handleToggleLike(currentTrack)}
                      aria-label="Sukai lagu"
                    >
                      {isTrackLiked(library.likedTracks, currentTrack) ? '♥' : '♡'}
                    </button>
                  </div>

                  <input
                    type="range"
                    className="np-seek-range"
                    min={0}
                    max={Math.max(1, currentDuration)}
                    value={Math.min(playerState.positionSec, Math.max(1, currentDuration))}
                    onChange={(e) => handleSeek(Number(e.target.value))}
                    aria-label="Posisi lagu"
                  />
                  <div className="tabular-nums" style={{ display: 'flex', justifyContent: 'space-between', fontSize: '12px', color: 'var(--text-secondary)', marginTop: '2px' }}>
                    <span>{formatTime(playerState.positionSec)}</span>
                    <span>{formatTime(currentDuration)}</span>
                  </div>

                  <div className="np-controls">
                    <button
                      type="button"
                      className={`icon-btn${playerState.isShuffled ? ' is-active' : ''}`}
                      onClick={() => machine.toggleShuffle()}
                      aria-label="Acak"
                    >
                      ⇄
                    </button>
                    <button type="button" className="icon-btn" onClick={() => machine.previous()} aria-label="Sebelumnya" style={{ fontSize: '22px' }}>
                      ⏮
                    </button>
                    <button
                      type="button"
                      className="np-main-play"
                      onClick={() => machine.togglePlay()}
                      aria-label={playerState.status === 'playing' ? 'Jeda' : 'Putar'}
                    >
                      {playerState.status === 'loading' ? '…' : playerState.status === 'playing' ? '❚❚' : '▶'}
                    </button>
                    <button type="button" className="icon-btn" onClick={() => machine.next()} aria-label="Berikutnya" style={{ fontSize: '22px' }}>
                      ⏭
                    </button>
                    <button
                      type="button"
                      className={`icon-btn${playerState.repeatMode !== 'off' ? ' is-active' : ''}`}
                      onClick={() => machine.cycleRepeatMode()}
                      aria-label="Ulangi"
                    >
                      {playerState.repeatMode === 'one' ? '↻1' : '↻'}
                    </button>
                  </div>
                </div>
              </div>
            )}

            {npTab === 'lyrics' && (
              <div>
                {isLoadingLyrics && (
                  <p className="section-sub" style={{ textAlign: 'center', padding: '24px 0' }}>
                    Memuat lirik...
                  </p>
                )}
                {!isLoadingLyrics && !lyrics?.available && (
                  <p className="section-sub" style={{ textAlign: 'center', padding: '24px 0' }}>
                    Lirik tidak ditemukan untuk lagu ini.
                  </p>
                )}
                {!isLoadingLyrics && lyrics?.available && lyrics.hasTimestamps && (
                  <div style={{ display: 'flex', flexDirection: 'column', gap: '4px' }}>
                    {lyrics.lines.map((line, idx) => {
                      const active = idx === activeLyricIndex;
                      return (
                        <button
                          key={`${line.startMs}-${idx}`}
                          ref={active ? activeLyricRef : undefined}
                          type="button"
                          className={`lyric-line${active ? ' is-active' : ''}`}
                          onClick={() => handleSeek(line.startMs / 1000)}
                        >
                          {line.text}
                        </button>
                      );
                    })}
                  </div>
                )}
                {!isLoadingLyrics && lyrics?.available && !lyrics.hasTimestamps && (
                  <pre style={{ whiteSpace: 'pre-wrap', fontFamily: 'inherit', fontSize: '16px', lineHeight: 1.7, color: 'var(--text-primary)' }}>
                    {lyrics.text}
                  </pre>
                )}
                {!isLoadingLyrics && lyrics?.available && lyrics.source && (
                  <p className="section-sub" style={{ textAlign: 'center', marginTop: '18px', fontSize: '12px' }}>
                    Sumber: {lyrics.source}
                  </p>
                )}
              </div>
            )}

            {npTab === 'queue' && (
              <div>
                {playerState.queue.length === 0 ? (
                  <p className="section-sub">Antrean kosong.</p>
                ) : (
                  <div ref={dragListRef}>
                    {playerState.queue.map((track, idx) =>
                      renderTrackRow(
                        track,
                        () => machine.playIndex(idx),
                        idx !== playerState.currentIndex ? (
                          <button
                            type="button"
                            className="icon-btn"
                            aria-label="Hapus dari antrean"
                            onClick={() => machine.removeFromQueue(idx)}
                          >
                            ✕
                          </button>
                        ) : undefined,
                        {
                          listKey: 'queue',
                          index: idx,
                          onCommit: (from, to) => {
                            if (from !== to) {
                              machine.reorderQueue(from, to);
                            }
                          },
                        }
                      )
                    )}
                  </div>
                )}
              </div>
            )}
          </div>
        </div>
      )}

      {trackMenu && (
        <>
          <div className="track-menu-backdrop" onClick={() => setTrackMenu(null)} />
          <div
            className="track-menu-popover"
            role="menu"
            style={{ top: `${trackMenu.top}px`, right: `${trackMenu.right}px` }}
          >
            <button
              type="button"
              className="track-menu-item"
              role="menuitem"
              onClick={() => {
                machine.playNext(trackMenu.track);
                setTrackMenu(null);
                showToast('Akan diputar berikutnya');
              }}
            >
              <svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round" aria-hidden="true">
                <path d="M3 6h14M3 12h10M3 18h7" />
                <polygon points="16 12 22 15.5 16 19 16 12" fill="currentColor" stroke="none" />
              </svg>
              <span>Putar Berikutnya</span>
            </button>
            <button
              type="button"
              className="track-menu-item"
              role="menuitem"
              onClick={() => {
                machine.addToQueue(trackMenu.track);
                setTrackMenu(null);
                showToast('Ditambahkan ke antrean');
              }}
            >
              <svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round" aria-hidden="true">
                <path d="M3 6h18M3 12h18M3 18h10" />
                <polygon points="17 15 22 18 17 21 17 15" fill="currentColor" stroke="none" />
              </svg>
              <span>Tambah ke Antrean</span>
            </button>
            <button
              type="button"
              className="track-menu-item"
              role="menuitem"
              onClick={() => {
                const t = trackMenu.track;
                setTrackMenu(null);
                setPlaylistPickerTrack(t);
              }}
            >
              <svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" aria-hidden="true">
                <path d="M12 5v14M5 12h14" />
              </svg>
              <span>Tambah ke Playlist</span>
            </button>
            <button
              type="button"
              className="track-menu-item"
              role="menuitem"
              onClick={() => {
                const t = trackMenu.track;
                setTrackMenu(null);
                if (isTrackOffline(t)) {
                  void handleDeleteOffline(t);
                } else {
                  void handleDownloadOffline(t);
                }
              }}
            >
              <svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round" aria-hidden="true">
                <path d="M21 15v4a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2v-4" />
                <polyline points="7 10 12 15 17 10" />
                <line x1="12" y1="15" x2="12" y2="3" />
              </svg>
              <span>
                {(() => {
                  const vid = trackMenu.track.sourceId || trackMenu.track.id.replace('ytmusic:', '');
                  if (downloadingIds[vid]) {
                    const p = downloadProgress[vid];
                    return p ? `Mengunduh (${p.percent}%)...` : 'Mengunduh...';
                  }
                  return isTrackOffline(trackMenu.track) ? 'Hapus dari Offline' : 'Simpan Offline';
                })()}
              </span>
            </button>
          </div>
        </>
      )}

      {playlistPickerTrack && (
        <div className="modal-backdrop" onClick={() => setPlaylistPickerTrack(null)}>
          <div className="modal-sheet" onClick={(e) => e.stopPropagation()}>
            <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', marginBottom: '12px' }}>
              <h3 className="section-heading" style={{ marginBottom: 0 }}>Tambah ke Playlist</h3>
              <button type="button" className="icon-btn" onClick={() => setPlaylistPickerTrack(null)}>✕</button>
            </div>
            {library.playlists.length === 0 ? (
              <p className="section-sub" style={{ marginBottom: '12px' }}>
                Belum ada playlist. Buat dulu di tab <strong>Koleksi → Playlist</strong>.
              </p>
            ) : (
              <div style={{ display: 'flex', flexDirection: 'column', gap: '8px' }}>
                {library.playlists.map((pl) => (
                  <button
                    key={pl.id}
                    type="button"
                    className="card-box"
                    style={{ textAlign: 'left', marginBottom: 0, width: '100%' }}
                    onClick={() => {
                      setLibrary((prev) => ({
                        ...prev,
                        playlists: addTrackToPlaylist(prev.playlists, pl.id, playlistPickerTrack),
                      }));
                      setPlaylistPickerTrack(null);
                      showToast(`Ditambahkan ke ${pl.name}`);
                    }}
                  >
                    <div style={{ fontWeight: 700, fontSize: '14.5px', color: 'var(--text-primary)' }}>{pl.name}</div>
                    <div style={{ fontSize: '12px', color: 'var(--text-secondary)' }}>{pl.tracks.length} lagu</div>
                  </button>
                ))}
              </div>
            )}
          </div>
        </div>
      )}

      {toast && <div className="toast-pill">{toast}</div>}
    </div>
  );
};
