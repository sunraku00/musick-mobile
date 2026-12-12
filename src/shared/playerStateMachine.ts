import type { Track } from './types';

export type PlayerStatus = 'idle' | 'loading' | 'playing' | 'paused' | 'error';
export type RepeatMode = 'off' | 'all' | 'one';

export interface PlayerError {
  code: string;
  message: string;
}

export interface PlayerTrackItem extends Track {
  originalPosition?: number;
}

/**
 * Validasi apakah trek memenuhi syarat pemutaran (YouTube video ID 11 karakter).
 * Trek mock diizinkan hanya jika source === 'mock'.
 */
export function isValidTrackForPlayback(track: Track | null | undefined): boolean {
  if (!track) return false;
  const sourceId = track.sourceId || (track.id.startsWith('ytmusic:') ? track.id.slice(8) : track.id);
  if (!sourceId) return false;
  if (track.source === 'mock') return true;
  // Format video YouTube selalu terdiri dari tepat 11 karakter [a-zA-Z0-9_-]
  return /^[a-zA-Z0-9_-]{11}$/.test(sourceId);
}

export interface PlayerState {
  queue: PlayerTrackItem[];
  currentIndex: number;
  currentTrack: PlayerTrackItem | null;
  status: PlayerStatus;
  positionSec: number;
  durationSec: number;
  volume: number;
  isMuted: boolean;
  retryCount: number;
  consecutiveSkips: number;
  error: PlayerError | null;
  repeatMode: RepeatMode;
  isShuffled: boolean;
  playRequestId: number;
}

export type PlayerEvent =
  | { type: 'STATE_CHANGED'; state: PlayerState }
  | { type: 'NEED_RESOLVE'; track: Track; startPositionSec: number; playRequestId: number; isRetry?: boolean }
  | { type: 'TOAST'; message: string };

export class PlayerStateMachine {
  private queue: PlayerTrackItem[] = [];
  private originalQueue: PlayerTrackItem[] = [];
  private currentIndex: number = -1;
  private status: PlayerStatus = 'idle';
  private positionSec: number = 0;
  private durationSec: number = 0;
  private volume: number = 1.0;
  private isMuted: boolean = false;
  private retryCount: number = 0;
  private consecutiveSkips: number = 0;
  private error: PlayerError | null = null;
  private repeatMode: RepeatMode = 'off';
  private isShuffled: boolean = false;
  private playRequestId: number = 0;
  public currentSelectionType: 'user_click' | 'natural_transition' | 'user_nav' = 'user_click';

  private listeners: ((event: PlayerEvent) => void)[] = [];

  constructor(initialVolume = 1.0) {
    this.volume = Math.max(0, Math.min(1, initialVolume));
  }

  subscribe(listener: (event: PlayerEvent) => void): () => void {
    this.listeners.push(listener);
    return () => {
      this.listeners = this.listeners.filter((l) => l !== listener);
    };
  }

  private emit(event: PlayerEvent): void {
    for (const listener of this.listeners) {
      listener(event);
    }
  }

  private notifyStateChange(): void {
    this.emit({ type: 'STATE_CHANGED', state: this.getState() });
  }

  getState(): PlayerState {
    const currentTrack = this.queue[this.currentIndex] ?? null;
    return {
      queue: [...this.queue],
      currentIndex: this.currentIndex,
      currentTrack,
      status: this.status,
      positionSec: this.positionSec,
      durationSec: this.durationSec,
      volume: this.volume,
      isMuted: this.isMuted,
      retryCount: this.retryCount,
      consecutiveSkips: this.consecutiveSkips,
      error: this.error ? { ...this.error } : null,
      repeatMode: this.repeatMode,
      isShuffled: this.isShuffled,
      playRequestId: this.playRequestId,
    };
  }

  /**
   * Memulihkan antrean dan status pemutaran dari database lokal.
   * Pemutar dipulihkan dalam keadaan JEDA (paused) sesuai PRD F2.
   */
  restoreState(saved: {
    queue: Track[];
    currentIndex: number;
    positionSec?: number;
    volume?: number;
    isMuted?: boolean;
    repeatMode?: RepeatMode;
    isShuffled?: boolean;
  }): void {
    if (!saved.queue || saved.queue.length === 0) return;

    // Abaikan trek tiruan / ber-ID tidak valid saat pemulihan tanpa menghapus dari database
    const validSavedQueue = saved.queue.filter(isValidTrackForPlayback);
    if (validSavedQueue.length === 0) return;

    this.queue = validSavedQueue.map((t, idx) => ({
      ...t,
      originalPosition: (t as any).originalPosition ?? idx,
    }));
    this.originalQueue = [...this.queue].sort(
      (a, b) => (a.originalPosition ?? 0) - (b.originalPosition ?? 0)
    );

    const targetIdx = Math.max(0, Math.min(saved.currentIndex, this.queue.length - 1));
    this.currentIndex = targetIdx;
    this.positionSec = Math.max(0, saved.positionSec || 0);
    this.durationSec = this.queue[targetIdx]?.durationSec || 0;
    this.status = 'paused';
    if (typeof saved.volume === 'number') {
      this.volume = Math.max(0, Math.min(1, saved.volume));
    }
    if (typeof saved.isMuted === 'boolean') {
      this.isMuted = saved.isMuted;
    }
    if (saved.repeatMode) {
      this.repeatMode = saved.repeatMode;
    }
    if (typeof saved.isShuffled === 'boolean') {
      this.isShuffled = saved.isShuffled;
    }
    this.retryCount = 0;
    this.consecutiveSkips = 0;
    this.error = null;
    this.notifyStateChange();
  }

  /**
   * Setel antrean baru dan mulai memutar lagu pada indeks yang ditentukan (default: 0).
   * Parameter options.deduplicate menentukan apakah deduplikasi dilakukan (hanya untuk antrean Pencarian).
   * Untuk Playlist, Lagu Disukai, dan Album: duplikat dipertahankan sepenuhnya sesuai DB / pilihan pengguna.
   */
  setQueue(
    tracks: readonly Track[],
    startIndex = 0,
    selectionType: 'user_click' | 'natural_transition' | 'user_nav' = 'user_click',
    options?: { deduplicate?: boolean }
  ): void {
    if (!tracks || tracks.length === 0) {
      this.queue = [];
      this.originalQueue = [];
      this.currentIndex = -1;
      this.status = 'idle';
      this.positionSec = 0;
      this.durationSec = 0;
      this.error = null;
      this.notifyStateChange();
      return;
    }

    // Filter hanya trek yang valid untuk pemutaran
    const validTracks = tracks.filter(isValidTrackForPlayback);
    if (validTracks.length === 0) {
      this.queue = [];
      this.originalQueue = [];
      this.currentIndex = -1;
      this.status = 'idle';
      this.positionSec = 0;
      this.durationSec = 0;
      this.error = null;
      this.notifyStateChange();
      return;
    }

    const safeStartIndex = Math.max(0, Math.min(startIndex, validTracks.length - 1));

    let finalTracks: Track[];
    let targetIndex: number;

    if (options?.deduplicate) {
      // Deduplikasi scoped: KHUSUS untuk antrean yang dibentuk dari hasil Pencarian
      const targetTrack = validTracks[safeStartIndex];
      const targetKey = targetTrack.sourceId || targetTrack.id;

      const seenKeys = new Set<string>();
      const seenTitles = new Set<string>();
      const deduplicated: Track[] = [];

      for (let i = 0; i < validTracks.length; i++) {
        const t = validTracks[i];
        const key = t.sourceId || t.id;
        const firstArtist = t.artists && t.artists.length > 0 ? t.artists[0].name : '';
        const normTitle = (t.title || '').trim().toLowerCase().replace(/[\s.\-_]+/g, '');
        const normArtist = firstArtist.trim().toLowerCase().replace(/[\s.\-_]+/g, '');

        // Versi khusus (Live, Remix, Acoustic, Cover, Konser) TIDAK boleh dibuang sebagai duplikat lagu studio
        const hasVersionMarker = /(?:live|remix|acoustic|akustik|cover|konser|unplugged|karaoke|instrumental|orchestra|orchestral|version|versi|mix)/i.test(t.title || '');
        const titleKey = normTitle && normArtist ? (hasVersionMarker ? `${normTitle}::${normArtist}::${key}` : `${normTitle}::${normArtist}`) : '';

        const isTarget = i === safeStartIndex || key === targetKey;

        if (!seenKeys.has(key) && (!titleKey || !seenTitles.has(titleKey) || isTarget)) {
          seenKeys.add(key);
          if (titleKey) seenTitles.add(titleKey);
          deduplicated.push(t);
        }
      }

      finalTracks = deduplicated;
      targetIndex = finalTracks.findIndex((t) => (t.sourceId || t.id) === targetKey);
      if (targetIndex < 0) targetIndex = 0;
    } else {
      // Sumber lain (Playlist, Lagu Disukai, Album, Antrean Pengguna):
      // JANGAN deduplikasi! Pertahankan seluruh entri lagu sesuai database/pilihan pengguna.
      finalTracks = [...validTracks];
      targetIndex = safeStartIndex;
    }

    const items: PlayerTrackItem[] = finalTracks.map((t, idx) => ({
      ...t,
      originalPosition: (t as any).originalPosition ?? idx,
    }));

    this.originalQueue = [...items];

    if (this.isShuffled) {
      // Jika mode acak sedang aktif, pertahankan status acak (jangan dimatikan paksa)
      // Lagu yang dipilih pengguna diletakkan di indeks 0, sisanya diacak dengan Fisher-Yates
      const chosenItem = items[targetIndex];
      const others = items.filter((_, idx) => idx !== targetIndex);

      for (let i = others.length - 1; i > 0; i--) {
        const j = Math.floor(Math.random() * (i + 1));
        [others[i], others[j]] = [others[j], others[i]];
      }

      this.queue = [chosenItem, ...others];
      this.playIndex(0, selectionType);
    } else {
      this.queue = [...items];
      this.playIndex(targetIndex, selectionType);
    }
  }

  /**
   * Putar lagu pada indeks tertentu dalam antrean.
   */
  playIndex(
    index: number,
    selectionType: 'user_click' | 'natural_transition' | 'user_nav' = 'user_click'
  ): void {
    if (index < 0 || index >= this.queue.length) return;

    this.playRequestId += 1;
    this.currentIndex = index;
    this.currentSelectionType = selectionType;
    const track = this.queue[index];
    this.status = 'loading';
    this.positionSec = 0;
    this.durationSec = track.durationSec || 0;
    this.retryCount = 0;
    this.error = null;

    this.notifyStateChange();
    this.emit({ type: 'NEED_RESOLVE', track, startPositionSec: 0, playRequestId: this.playRequestId });
  }

  /**
   * Mengatur stream siap dimainkan (dipanggil oleh audio engine setelah resolveStream sukses).
   */
  onStreamResolved(requestId?: number): void {
    if (requestId !== undefined && requestId !== this.playRequestId) {
      return;
    }
    if (this.status === 'loading') {
      this.status = 'playing';
      this.notifyStateChange();
    }
  }

  play(): void {
    if (this.status === 'paused') {
      this.status = 'playing';
      this.notifyStateChange();
    } else if (this.status === 'idle' && this.queue.length > 0) {
      this.playIndex(0);
    }
  }

  pause(): void {
    if (this.status === 'playing' || this.status === 'loading') {
      this.status = 'paused';
      this.notifyStateChange();
    }
  }

  togglePlay(): void {
    if (this.status === 'playing') {
      this.pause();
    } else {
      this.play();
    }
  }

  seek(newPositionSec: number): void {
    if (!this.queue[this.currentIndex]) return;

    if (this.durationSec > 0 && newPositionSec >= this.durationSec) {
      this.positionSec = this.durationSec;
      this.notifyStateChange();
      this.handleTrackEnded();
      return;
    }

    this.positionSec = Math.max(0, newPositionSec);
    this.notifyStateChange();
  }

  onTimeUpdate(currentSec: number, durationSec?: number): void {
    // Abaikan jika tidak sedang playing (mencegah residual audio menimpa posisi 0)
    if (this.status !== 'playing') {
      return;
    }

    this.positionSec = Math.max(0, currentSec);
    if (durationSec && durationSec > 0) {
      this.durationSec = durationSec;
    }

    if (this.positionSec > 5 && this.consecutiveSkips > 0) {
      this.consecutiveSkips = 0;
    }

    this.notifyStateChange();
  }

  previous(): void {
    if (this.positionSec > 3) {
      this.seek(0);
      return;
    }

    if (this.currentIndex > 0) {
      this.playIndex(this.currentIndex - 1, 'user_nav');
    } else if (this.repeatMode === 'all' && this.queue.length > 0) {
      this.playIndex(this.queue.length - 1, 'user_nav');
    } else {
      this.seek(0);
    }
  }

  next(selectionType: 'natural_transition' | 'user_nav' = 'user_nav'): void {
    if (this.currentIndex < this.queue.length - 1) {
      this.playIndex(this.currentIndex + 1, selectionType);
    } else {
      if (this.repeatMode === 'all' && this.queue.length > 0) {
        if (this.isShuffled && this.queue.length > 1) {
          // Siklus acak selesai. Mulai siklus permutasi Fisher-Yates baru!
          // Trek yang baru saja selesai tidak boleh langsung menjadi lagu pertama siklus baru
          const lastTrack = this.queue[this.currentIndex];
          const lastKey = lastTrack.sourceId || lastTrack.id;
          const newShuffled = [...this.originalQueue];

          // Permutasi Fisher-Yates tanpa pengembalian
          for (let i = newShuffled.length - 1; i > 0; i--) {
            const j = Math.floor(Math.random() * (i + 1));
            [newShuffled[i], newShuffled[j]] = [newShuffled[j], newShuffled[i]];
          }

          // Pastikan lagu pertama siklus baru bukan lagu terakhir yang baru saja selesai
          if ((newShuffled[0].sourceId || newShuffled[0].id) === lastKey) {
            const swapIdx = 1 + Math.floor(Math.random() * (newShuffled.length - 1));
            [newShuffled[0], newShuffled[swapIdx]] = [newShuffled[swapIdx], newShuffled[0]];
          }

          this.queue = newShuffled;
          this.playIndex(0, selectionType);
        } else {
          this.playIndex(0, selectionType);
        }
      } else {
        this.status = 'idle';
        this.positionSec = 0;
        this.notifyStateChange();
      }
    }
  }

  handleTrackEnded(): void {
    if (this.repeatMode === 'one') {
      if (this.currentIndex >= 0 && this.queue[this.currentIndex]) {
        this.playIndex(this.currentIndex, 'natural_transition');
        return;
      }
    }
    this.next('natural_transition');
  }

  handleStreamError(errorCode: string, errorMessage: string): void {
    const currentTrack = this.queue[this.currentIndex];
    if (!currentTrack) return;

    const isInvalidTrack = !isValidTrackForPlayback(currentTrack);

    // 1. Jika bridge belum siap, jangan hitung sebagai kegagalan trek dan jangan naikkan consecutiveSkips
    if (errorCode === 'BRIDGE_NOT_READY') {
      this.status = 'paused';
      this.error = {
        code: 'BRIDGE_NOT_READY',
        message: 'Mesin musik sedang disiapkan. Silakan tekan Coba lagi.',
      };
      this.emit({
        type: 'TOAST',
        message: 'Mesin musik sedang disiapkan... Silakan tekan Coba lagi.',
      });
      this.notifyStateChange();
      return;
    }

    // 2. Trek ber-ID tidak valid / tiruan langsung diabaikan tanpa retry dan tanpa menaikkan consecutiveSkips
    if (isInvalidTrack) {
      if (this.currentIndex < this.queue.length - 1) {
        this.playIndex(this.currentIndex + 1, 'natural_transition');
      } else {
        this.status = 'idle';
        this.notifyStateChange();
      }
      return;
    }

    // 3. Retry 1x pada lagu yang sama (paksa bypass cache stream yang rusak)
    if (this.retryCount < 1) {
      this.retryCount += 1;
      this.status = 'loading';
      this.notifyStateChange();
      this.emit({
        type: 'NEED_RESOLVE',
        track: currentTrack,
        startPositionSec: this.positionSec,
        playRequestId: this.playRequestId,
        isRetry: true,
      });
      return;
    }

    this.retryCount = 0;

    // 4. ATURAN LOMPAT (Task B):
    // Kegagalan pada trek yang DIKLIK PENGGUNA (user_click) TIDAK BOLEH memicu lompatan otomatis ke trek lain!
    // Pengguna tetap pada trek tersebut dengan status error dan tombol "Coba lagi".
    if (this.currentSelectionType === 'user_click') {
      this.status = 'error';
      let cleanMsg = errorMessage;
      if (errorCode === 'NETWORK') {
        cleanMsg = 'Tidak ada koneksi internet. Periksa koneksi internet Anda.';
      } else if (errorCode === 'UNAVAILABLE') {
        cleanMsg = `Lagu "${currentTrack.title}" tidak tersedia dari sumber.`;
      } else if (errorCode === 'BLOCKED') {
        cleanMsg = 'Akses dibatasi oleh sumber musik (deteksi bot/jaringan). Silakan coba lagi.';
      } else if (errorCode === 'RATE_LIMITED') {
        cleanMsg = 'Terlalu banyak permintaan. Silakan tunggu beberapa saat.';
      } else if (errorCode === 'TIMEOUT') {
        cleanMsg = 'Waktu permintaan habis saat mengambil audio.';
      }
      this.error = {
        code: errorCode,
        message: cleanMsg,
      };
      this.notifyStateChange();
      return;
    }

    // 5. Lompat otomatis HANYA untuk transisi alami (lagu selesai) atau tombol berikutnya (user_nav)
    this.consecutiveSkips += 1;
    this.emit({
      type: 'TOAST',
      message: `Melewati "${currentTrack.title}": tidak tersedia`,
    });

    if (this.consecutiveSkips >= 5) {
      this.status = 'error';
      const loopMsg = errorCode === 'NETWORK'
        ? 'Pemutaran dihentikan: 5 trek berturut-turut gagal dimuat. Periksa koneksi internet Anda.'
        : `Pemutaran dihentikan: 5 trek berturut-turut gagal dimuat (${errorMessage || 'konten tidak tersedia'}).`;
      this.error = {
        code: 'LOOP_GUARD',
        message: loopMsg,
      };
      this.notifyStateChange();
      return;
    }

    if (this.currentIndex < this.queue.length - 1) {
      this.playIndex(this.currentIndex + 1, 'natural_transition');
    } else if (this.repeatMode === 'all' && this.queue.length > 0) {
      this.playIndex(0, 'natural_transition');
    } else {
      this.status = 'idle';
      this.notifyStateChange();
    }
  }

  /**
   * Perbarui daftar lagu berikutnya di latar belakang tanpa mengganggu lagu yang sedang berputar.
   * Hanya berlaku jika lagu yang sedang aktif masih cocok dengan expectedTrackId.
   */
  replaceUpcomingQueue(expectedTrackId: string, upcomingTracks: readonly Track[]): void {
    const current =
      this.currentIndex >= 0 && this.currentIndex < this.queue.length
        ? this.queue[this.currentIndex]
        : null;
    if (!current || current.id !== expectedTrackId) return;

    const validUpcoming = upcomingTracks.filter(isValidTrackForPlayback);
    this.queue = [current, ...validUpcoming];
    this.originalQueue = [current, ...validUpcoming];
    this.currentIndex = 0;
    this.notifyStateChange();
  }

  setVolume(vol: number): void {
    this.volume = Math.max(0, Math.min(1, vol));
    if (this.volume > 0 && this.isMuted) {
      this.isMuted = false;
    }
    this.notifyStateChange();
  }

  toggleMute(): void {
    this.isMuted = !this.isMuted;
    this.notifyStateChange();
  }

  // =========================================================================
  // Fitur M2.2: Repeat (off | all | one)
  // =========================================================================
  cycleRepeatMode(): RepeatMode {
    if (this.repeatMode === 'off') {
      this.repeatMode = 'all';
    } else if (this.repeatMode === 'all') {
      this.repeatMode = 'one';
    } else {
      this.repeatMode = 'off';
    }
    this.notifyStateChange();
    return this.repeatMode;
  }

  setRepeatMode(mode: RepeatMode): void {
    this.repeatMode = mode;
    this.notifyStateChange();
  }

  // =========================================================================
  // Fitur M2.2: Shuffle (Acak)
  // =========================================================================
  toggleShuffle(): boolean {
    this.setShuffle(!this.isShuffled);
    return this.isShuffled;
  }

  setShuffle(enabled: boolean): void {
    if (this.isShuffled === enabled) return;
    this.isShuffled = enabled;

    const currentTrack = this.queue[this.currentIndex];

    if (enabled) {
      // 1. Acak antrean dengan Fisher-Yates
      // Lagu yang sedang diputar (currentTrack) TIDAK ikut diacak
      if (this.queue.length <= 1) {
        this.notifyStateChange();
        return;
      }

      const others = this.queue.filter((_, idx) => idx !== this.currentIndex);

      // Fisher-Yates shuffle
      for (let i = others.length - 1; i > 0; i--) {
        const j = Math.floor(Math.random() * (i + 1));
        [others[i], others[j]] = [others[j], others[i]];
      }

      // Pastikan tidak ada dua lagu yang sama persis berdampingan jika ada duplikat
      for (let i = 0; i < others.length - 1; i++) {
        if (others[i].id === others[i + 1].id) {
          // Tukar dengan elemen lain yang berbeda
          const swapIdx = others.findIndex((t, idx) => idx > i + 1 && t.id !== others[i].id);
          if (swapIdx !== -1) {
            [others[i + 1], others[swapIdx]] = [others[swapIdx], others[i + 1]];
          }
        }
      }

      // Pertahankan currentTrack di posisinya atau di awal
      if (currentTrack) {
        this.queue = [currentTrack, ...others];
        this.currentIndex = 0;
      } else {
        this.queue = others;
      }
    } else {
      // 2. Matikan acak: pulihkan urutan semula berdasarkan originalPosition
      this.queue = [...this.originalQueue];
      if (currentTrack) {
        const foundIdx = this.queue.findIndex(
          (t) =>
            t.originalPosition !== undefined &&
            t.originalPosition === (currentTrack as any).originalPosition
        );
        this.currentIndex = foundIdx >= 0 ? foundIdx : this.queue.findIndex((t) => t.id === currentTrack.id);
        if (this.currentIndex < 0) this.currentIndex = 0;
      }
    }

    this.notifyStateChange();
  }

  // =========================================================================
  // Fitur M2.2: Manipulasi Antrean (Queue Manipulation)
  // =========================================================================
  playNext(track: Track): void {
    const nextOriginalPos =
      this.originalQueue.reduce((max, t) => Math.max(max, t.originalPosition ?? 0), 0) + 1;

    const item: PlayerTrackItem = {
      ...track,
      originalPosition: nextOriginalPos,
    };

    const insertIdx = this.currentIndex >= 0 ? this.currentIndex + 1 : 0;
    this.queue.splice(insertIdx, 0, item);
    this.originalQueue.push(item);

    this.notifyStateChange();
  }

  addToQueue(track: Track): void {
    const nextOriginalPos =
      this.originalQueue.reduce((max, t) => Math.max(max, t.originalPosition ?? 0), 0) + 1;

    const item: PlayerTrackItem = {
      ...track,
      originalPosition: nextOriginalPos,
    };

    this.queue.push(item);
    this.originalQueue.push(item);

    this.notifyStateChange();
  }

  removeFromQueue(index: number): void {
    if (index < 0 || index >= this.queue.length) return;

    const removed = this.queue.splice(index, 1)[0];
    const origIdx = this.originalQueue.findIndex(
      (t) => t.id === removed.id && t.originalPosition === removed.originalPosition
    );
    if (origIdx >= 0) {
      this.originalQueue.splice(origIdx, 1);
    }

    if (this.queue.length === 0) {
      this.currentIndex = -1;
      this.status = 'idle';
      this.positionSec = 0;
      this.durationSec = 0;
    } else if (index < this.currentIndex) {
      this.currentIndex -= 1;
    } else if (index === this.currentIndex) {
      if (this.currentIndex >= this.queue.length) {
        this.currentIndex = this.queue.length - 1;
      }
      if (this.status === 'playing' || this.status === 'loading') {
        this.playIndex(this.currentIndex);
        return;
      }
    }

    this.notifyStateChange();
  }

  reorderQueue(fromIndex: number, toIndex: number): void {
    if (
      fromIndex < 0 ||
      fromIndex >= this.queue.length ||
      toIndex < 0 ||
      toIndex >= this.queue.length ||
      fromIndex === toIndex
    ) {
      return;
    }

    const [moved] = this.queue.splice(fromIndex, 1);
    this.queue.splice(toIndex, 0, moved);

    if (this.currentIndex === fromIndex) {
      this.currentIndex = toIndex;
    } else if (fromIndex < this.currentIndex && toIndex >= this.currentIndex) {
      this.currentIndex -= 1;
    } else if (fromIndex > this.currentIndex && toIndex <= this.currentIndex) {
      this.currentIndex += 1;
    }

    this.notifyStateChange();
  }
}
