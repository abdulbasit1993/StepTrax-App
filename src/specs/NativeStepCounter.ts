import type { TurboModule, CodegenTypes } from 'react-native';
import { TurboModuleRegistry } from 'react-native';

export type StepEvent = {
  steps: number; // current session total
  today: number; // today's total, counted natively
  dayKey: string; // YYYY-MM-DD that `today` belongs to
  source: string;
};

export interface Spec extends TurboModule {
  getSensorType(): Promise<string>;

  start(
    initialSteps: number,
    todaySteps: number,
    forceAccelerometer: boolean,
  ): Promise<string>;

  pause(): void;
  reset(): void;

  /** JSON: { running, steps, today, dayKey, source, completed: {day: steps} } */
  getServiceState(): Promise<string>;

  getItem(key: string): Promise<string>;
  setItem(key: string, value: string): void;

  exportBackup(suggestedName: string, jsonContent: string): Promise<boolean>;
  importBackup(): Promise<string>;

  readonly onStepUpdate: CodegenTypes.EventEmitter<StepEvent>;
}

export default TurboModuleRegistry.getEnforcing<Spec>('NativeStepCounter');
