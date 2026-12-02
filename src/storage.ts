import NativeStepCounter from './specs/NativeStepCounter';

const KEY = 'steptrax.v2';

export type WalkSession = {
  id: string;
  date: string; // YYYY-MM-DD
  startedAt: number; // epoch ms
  endedAt: number; // epoch ms
  steps: number;
};

export type ActiveSession = {
  date: string;
  startedAt: number;
  steps: number;
};

export type StepData = {
  daily: Record<string, number>;
  sessions: WalkSession[];
  activeSession: ActiveSession | null;
};

export const getDateKey = (d = new Date()): string => {
  const year = d.getFullYear();
  const month = String(d.getMonth() + 1).padStart(2, '0');
  const day = String(d.getDate()).padStart(2, '0');
  return `${year}-${month}-${day}`;
};

const EMPTY_DATA: StepData = {
  daily: {},
  sessions: [],
  activeSession: null,
};

export async function loadStepData(): Promise<StepData> {
  try {
    const raw = await NativeStepCounter.getItem(KEY);
    if (!raw) {
      return { ...EMPTY_DATA };
    }
    const parsed = JSON.parse(raw) as Partial<StepData>;
    return {
      daily:
        parsed.daily && typeof parsed.daily === 'object' ? parsed.daily : {},
      sessions: Array.isArray(parsed.sessions) ? parsed.sessions : [],
      activeSession: parsed.activeSession ?? null,
    };
  } catch {
    return { ...EMPTY_DATA };
  }
}

export function saveStepData(data: StepData): void {
  NativeStepCounter.setItem(KEY, JSON.stringify(data));
}

export type BackupFile = {
  app: 'StepTrax';
  version: number;
  exportedAt: string;
  data: {
    daily: Record<string, number>;
    sessions: WalkSession[];
  };
};

export function serializeBackup(data: StepData): string {
  const payload: BackupFile = {
    app: 'StepTrax',
    version: 1,
    exportedAt: new Date().toISOString(),
    data: {
      daily: { ...data.daily },
      sessions: [...data.sessions],
    },
  };
  return JSON.stringify(payload, null, 2);
}

export function parseAndMergeBackup(
  rawJson: string,
  current: StepData,
): { merged: StepData; addedDays: number; addedSessions: number } {
  let parsed: unknown;
  try {
    parsed = JSON.parse(rawJson);
  } catch {
    throw new Error('The selected file is not valid JSON.');
  }

  if (!parsed || typeof parsed !== 'object') {
    throw new Error('Invalid backup file format.');
  }

  const root = parsed as Record<string, unknown>;
  // Supports both the wrapped BackupFile format and raw `steptrax.v2` JSON
  const source =
    root.app === 'StepTrax' && root.data && typeof root.data === 'object'
      ? (root.data as Record<string, unknown>)
      : root;

  if (!source.daily && !source.sessions) {
    throw new Error('This file does not contain StepTrax step records.');
  }

  const nextDaily: Record<string, number> = { ...current.daily };
  let addedDays = 0;

  if (source.daily && typeof source.daily === 'object') {
    for (const [day, val] of Object.entries(
      source.daily as Record<string, unknown>,
    )) {
      const steps = Number(val);
      if (
        /^\d{4}-\d{2}-\d{2}$/.test(day) &&
        Number.isFinite(steps) &&
        steps >= 0
      ) {
        const cleanSteps = Math.floor(steps);
        if (cleanSteps > (nextDaily[day] ?? 0)) {
          nextDaily[day] = cleanSteps;
          addedDays++;
        }
      }
    }
  }

  const existingIds = new Set(current.sessions.map(s => s.id));
  const importedSessions: WalkSession[] = [];

  if (Array.isArray(source.sessions)) {
    for (const item of source.sessions) {
      if (!item || typeof item !== 'object') continue;
      const s = item as Record<string, unknown>;
      const id = typeof s.id === 'string' ? s.id : '';
      const date = typeof s.date === 'string' ? s.date : '';
      const startedAt = Number(s.startedAt);
      const endedAt = Number(s.endedAt);
      const steps = Number(s.steps);

      if (
        id &&
        /^\d{4}-\d{2}-\d{2}$/.test(date) &&
        Number.isFinite(startedAt) &&
        Number.isFinite(endedAt) &&
        Number.isFinite(steps) &&
        steps > 0 &&
        !existingIds.has(id)
      ) {
        existingIds.add(id);
        importedSessions.push({
          id,
          date,
          startedAt,
          endedAt,
          steps: Math.floor(steps),
        });
      }
    }
  }

  const mergedSessions = [...current.sessions, ...importedSessions].sort(
    (a, b) => b.startedAt - a.startedAt,
  );

  return {
    merged: {
      daily: nextDaily,
      sessions: mergedSessions,
      activeSession: current.activeSession,
    },
    addedDays,
    addedSessions: importedSessions.length,
  };
}
