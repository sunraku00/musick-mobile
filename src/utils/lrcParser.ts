import type { LyricsLine, LyricsResult } from '../shared/types';

const LRC_TAG_RX = /\[(\d{1,3}):(\d{2})(?:[.:](\d{1,3}))?\]/g;

export function parseClientLrcText(raw: string, sourceLabel = 'Lirik Kustom (Lokal)'): LyricsResult {
  const input = String(raw || '').trim();
  if (!input) {
    return { available: false, hasTimestamps: false, lines: [], text: '', source: null };
  }

  const timedEntries: { startMs: number; text: string }[] = [];
  const plainLines: string[] = [];

  for (const rawLine of input.split(/\r?\n/)) {
    const line = rawLine.trim();
    if (!line) continue;

    // Abaikan tag metadata LRC seperti [ar:...], [ti:...], [al:...], [by:...]
    if (/^\[(?:ar|ti|al|au|by|offset|length|re|ve):[^\]]*\]$/i.test(line)) {
      continue;
    }

    const matches = [...line.matchAll(LRC_TAG_RX)];
    const lyricText = line.replace(LRC_TAG_RX, '').trim();

    if (matches.length > 0) {
      if (!lyricText) continue;
      for (const m of matches) {
        const mins = Number(m[1]);
        const secs = Number(m[2]);
        const fracRaw = m[3] || '0';
        const ms =
          fracRaw.length === 1
            ? Number(fracRaw) * 100
            : fracRaw.length === 2
              ? Number(fracRaw) * 10
              : Number(fracRaw.slice(0, 3));
        const startMs = (mins * 60 + secs) * 1000 + ms;
        timedEntries.push({ startMs, text: lyricText });
      }
    } else {
      plainLines.push(line);
    }
  }

  if (timedEntries.length > 0) {
    timedEntries.sort((a, b) => a.startMs - b.startMs);
    const lines: LyricsLine[] = timedEntries.map((entry, idx) => {
      const next = timedEntries[idx + 1];
      const endMs = next ? Math.max(entry.startMs + 400, next.startMs) : entry.startMs + 4000;
      return {
        text: entry.text,
        startMs: entry.startMs,
        endMs,
      };
    });
    return {
      available: true,
      hasTimestamps: true,
      lines,
      text: lines.map((l) => l.text).join('\n'),
      source: sourceLabel,
    };
  }

  if (plainLines.length > 0) {
    return {
      available: true,
      hasTimestamps: false,
      lines: [],
      text: plainLines.join('\n'),
      source: sourceLabel,
    };
  }

  return { available: false, hasTimestamps: false, lines: [], text: '', source: null };
}

