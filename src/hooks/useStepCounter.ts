import { useCallback, useEffect, useRef, useState } from 'react';
import { AppState, PermissionsAndroid, Platform } from 'react-native';
import NativeStepCounter from '../specs/NativeStepCounter';
import {
  ActiveSession,
  getDateKey,
  loadStepData,
  parseAndMergeBackup,
  saveStepData,
  serializeBackup,
  StepData,
  WalkSession,
} from '../storage';

export type Status = 'loading' | 'idle' | 'running' | 'paused';
export type SensorKind = 'STEP_DETECTOR' | 'ACCELEROMETER' | 'NONE';

type NativeState = {
  running: boolean;
  steps: number;
  today: number;
  dayKey: string;
  source: string;
  completed: Record<string, number>;
};

const EMPTY_NATIVE: NativeState = {
  running: false,
  steps: 0,
  today: 0,
  dayKey: '',
  source: 'NONE',
  completed: {},
};

function parseNativeState(raw: string): NativeState {
  try {
    const p = JSON.parse(raw);
    return {
      running: !!p.running,
      steps: Number(p.steps) || 0,
      today: Number(p.today) || 0,
      dayKey: typeof p.dayKey === 'string' ? p.dayKey : '',
      source: typeof p.source === 'string' ? p.source : 'NONE',
      completed:
        p.completed && typeof p.completed === 'object' ? p.completed : {},
    };
  } catch {
    return EMPTY_NATIVE;
  }
}

// Step counts only ever grow within a day, so "take the larger value" is a
// safe, idempotent merge. Applying the same native state twice changes nothing.
function mergeDaily(
  daily: Record<string, number>,
  native: NativeState,
): Record<string, number> {
  const next = { ...daily };
  for (const [day, count] of Object.entries(native.completed)) {
    if (count > (next[day] ?? 0)) {
      next[day] = count;
    }
  }
  if (native.dayKey && native.today > (next[native.dayKey] ?? 0)) {
    next[native.dayKey] = native.today;
  }
  return next;
}

async function ensureActivityRecognition(): Promise<boolean> {
  // ACTIVITY_RECOGNITION became a runtime permission in Android 10 (API 29).
  if (Platform.OS !== 'android' || Platform.Version < 29) {
    return true;
  }
  const permission = PermissionsAndroid.PERMISSIONS.ACTIVITY_RECOGNITION;
  if (await PermissionsAndroid.check(permission)) {
    return true;
  }
  const result = await PermissionsAndroid.request(permission, {
    title: 'Count your steps',
    message:
      'StepTrax needs Physical activity access to count steps while your screen is off or the app is in the background.',
    buttonPositive: 'Allow',
    buttonNegative: 'Not now',
  });
  return result === PermissionsAndroid.RESULTS.GRANTED;
}

// Android 13+: lets the "StepTrax is counting" notification show. The service
// still runs if this is denied; the notification just lives in the task manager.
async function ensureNotificationPermission(): Promise<void> {
  if (Platform.OS !== 'android' || Platform.Version < 33) {
    return;
  }
  const permission = PermissionsAndroid.PERMISSIONS.POST_NOTIFICATIONS;
  if (await PermissionsAndroid.check(permission)) {
    return;
  }
  await PermissionsAndroid.request(permission, {
    title: 'Show step counter notification',
    message:
      'Android shows a small notification while StepTrax counts in the background.',
    buttonPositive: 'Allow',
    buttonNegative: 'Not now',
  });
}

export function useStepCounter() {
  const [steps, setSteps] = useState(0);
  const [todaySteps, setTodaySteps] = useState(0);
  const [dailyHistory, setDailyHistory] = useState<Record<string, number>>({});
  const [sessions, setSessions] = useState<WalkSession[]>([]);
  const [status, setStatus] = useState<Status>('loading');
  const [available, setAvailable] = useState<SensorKind>('NONE');
  const [source, setSource] = useState<SensorKind>('NONE');
  const [notice, setNotice] = useState<string | null>(null);

  const stepsRef = useRef(0);
  const statusRef = useRef<Status>('loading');
  statusRef.current = status;
  const dataRef = useRef<StepData>({
    daily: {},
    sessions: [],
    activeSession: null,
  });
  const sessionStartRef = useRef<number | null>(null);

  const persist = useCallback((nextData: StepData) => {
    dataRef.current = nextData;
    setDailyHistory({ ...nextData.daily });
    setSessions([...nextData.sessions]);
    setTodaySteps(nextData.daily[getDateKey()] ?? 0);
    saveStepData(nextData);
  }, []);

  // Adopt the native counters (from a live event or a state query).
  const applyNative = useCallback((n: NativeState) => {
    const nextSteps = Math.max(0, Math.floor(n.steps));
    const daily = mergeDaily(dataRef.current.daily, n);

    let activeSession = dataRef.current.activeSession;
    if (nextSteps > 0) {
      const startedAt = sessionStartRef.current ?? Date.now();
      sessionStartRef.current = startedAt;
      activeSession = { date: getDateKey(), startedAt, steps: nextSteps };
    }

    stepsRef.current = nextSteps;
    dataRef.current = { ...dataRef.current, daily, activeSession };
    setSteps(nextSteps);
    setDailyHistory(daily);
    setTodaySteps(daily[getDateKey()] ?? 0);
  }, []);

  useEffect(() => {
    let cancelled = false;
    (async () => {
      const [type, saved, rawNative] = await Promise.all([
        NativeStepCounter.getSensorType(),
        loadStepData(),
        NativeStepCounter.getServiceState(),
      ]);
      if (cancelled) {
        return;
      }
      const native = parseNativeState(rawNative);

      const today = getDateKey();
      let restoredSteps = 0;

      if (saved.activeSession) {
        if (saved.activeSession.date === today || native.running) {
          restoredSteps = saved.activeSession.steps;
          sessionStartRef.current = saved.activeSession.startedAt;
        } else if (saved.activeSession.steps > 0) {
          // Active session from a previous day: archive it automatically
          saved.sessions = [
            {
              id: `${saved.activeSession.startedAt}`,
              date: saved.activeSession.date,
              startedAt: saved.activeSession.startedAt,
              endedAt: saved.activeSession.startedAt,
              steps: saved.activeSession.steps,
            },
            ...saved.sessions,
          ];
          saved.activeSession = null;
        }
      }

      // The service may have counted while JS was asleep or the app was closed.
      saved.daily = mergeDaily(saved.daily, native);
      const adoptNativeSession =
        native.running ||
        (saved.activeSession !== null && native.steps > restoredSteps);
      if (adoptNativeSession) {
        restoredSteps = Math.max(restoredSteps, native.steps);
        if (restoredSteps > 0) {
          sessionStartRef.current = sessionStartRef.current ?? Date.now();
          saved.activeSession = {
            date: today,
            startedAt: sessionStartRef.current,
            steps: restoredSteps,
          };
        }
      }
      saveStepData(saved);

      dataRef.current = saved;
      stepsRef.current = restoredSteps;

      setSteps(restoredSteps);
      setDailyHistory(saved.daily);
      setSessions(saved.sessions);
      setTodaySteps(saved.daily[today] ?? 0);
      setAvailable(type as SensorKind);
      setSource((native.running ? native.source : type) as SensorKind);

      if (type === 'NONE') {
        setNotice('This device has no motion sensor StepTrax can use.');
      }
      setStatus(native.running ? 'running' : 'idle');
    })();

    const subscription = NativeStepCounter.onStepUpdate(event => {
      applyNative({
        running: true,
        steps: event.steps,
        today: event.today,
        dayKey: event.dayKey,
        source: event.source,
        completed: {},
      });
    });

    return () => {
      cancelled = true;
      subscription.remove();
      // Intentionally NOT calling NativeStepCounter.pause(): the foreground
      // service must keep counting after the UI goes away.
    };
  }, [applyNative]);

  // When the app returns to the foreground, resync with the service.
  useEffect(() => {
    const sub = AppState.addEventListener('change', async next => {
      if (next !== 'active' || statusRef.current === 'loading') {
        return;
      }
      try {
        const native = parseNativeState(
          await NativeStepCounter.getServiceState(),
        );
        if (native.running) {
          applyNative(native);
          setSource(native.source as SensorKind);
          setStatus('running');
        } else if (statusRef.current === 'running') {
          // Service is gone (e.g. killed by the OEM). Don't pretend to count.
          setStatus('paused');
        }
      } catch {}
    });
    return () => sub.remove();
  }, [applyNative]);

  // Debounced disk persistence while walking
  useEffect(() => {
    if (status === 'loading') {
      return;
    }
    const id = setTimeout(() => {
      saveStepData(dataRef.current);
    }, 400);
    return () => clearTimeout(id);
  }, [steps, status]);

  const start = useCallback(async () => {
    if (available === 'NONE') {
      return;
    }
    setNotice(null);

    // Required to run a "health" foreground service on Android 14+.
    if (!(await ensureActivityRecognition())) {
      setNotice(
        'Allow Physical activity in Settings so StepTrax can keep counting with the screen off.',
      );
      return;
    }
    await ensureNotificationPermission();

    try {
      const used = await NativeStepCounter.start(
        stepsRef.current,
        dataRef.current.daily[getDateKey()] ?? 0,
        available === 'ACCELEROMETER',
      );
      if (!sessionStartRef.current) {
        sessionStartRef.current = Date.now();
      }
      setSource(used as SensorKind);
      setStatus('running');
    } catch (e) {
      setNotice(e instanceof Error ? e.message : 'Could not start counting.');
    }
  }, [available]);

  const pause = useCallback(() => {
    NativeStepCounter.pause(); // stops the service
    saveStepData(dataRef.current);
    setStatus('paused');
  }, []);

  const reset = useCallback(() => {
    const completedSteps = stepsRef.current;
    const startedAt = sessionStartRef.current ?? Date.now();
    const endedAt = Date.now();

    let nextSessions = dataRef.current.sessions;
    if (completedSteps > 0) {
      const finishedSession: WalkSession = {
        id: `${startedAt}-${endedAt}`,
        date: getDateKey(new Date(startedAt)),
        startedAt,
        endedAt,
        steps: completedSteps,
      };
      nextSessions = [finishedSession, ...nextSessions];
    }

    NativeStepCounter.reset();
    stepsRef.current = 0;
    sessionStartRef.current = status === 'running' ? Date.now() : null;

    setSteps(0);
    persist({
      daily: dataRef.current.daily,
      sessions: nextSessions,
      activeSession:
        status === 'running'
          ? { date: getDateKey(), startedAt: Date.now(), steps: 0 }
          : null,
    });
    setStatus(prev => (prev === 'running' ? 'running' : 'idle'));
  }, [persist, status]);

  const exportData = useCallback(async (): Promise<boolean> => {
    const fileName = `steptrax-backup-${getDateKey()}.json`;
    const json = serializeBackup(dataRef.current);
    return NativeStepCounter.exportBackup(fileName, json);
  }, []);

  const importData = useCallback(async (): Promise<{
    cancelled: boolean;
    addedDays: number;
    addedSessions: number;
  }> => {
    const raw = await NativeStepCounter.importBackup();
    if (!raw) {
      return { cancelled: true, addedDays: 0, addedSessions: 0 };
    }

    const { merged, addedDays, addedSessions } = parseAndMergeBackup(
      raw,
      dataRef.current,
    );

    const todayKey = getDateKey();
    const prevToday = dataRef.current.daily[todayKey] ?? 0;
    const nextToday = merged.daily[todayKey] ?? 0;

    persist(merged);

    // If the foreground service is running and today's total increased,
    // restart the service with the new `todaySteps` so native state stays in sync.
    if (statusRef.current === 'running' && nextToday > prevToday) {
      NativeStepCounter.pause();
      await NativeStepCounter.start(
        stepsRef.current,
        nextToday,
        available === 'ACCELEROMETER',
      );
    }

    return { cancelled: false, addedDays, addedSessions };
  }, [available, persist]);

  return {
    steps,
    todaySteps,
    dailyHistory,
    sessions,
    status,
    source,
    notice,
    start,
    pause,
    reset,
    exportData,
    importData,
  };
}
