/**
 * In-memory list of devices currently long-polling GET /api/device/next-job.
 * When a new job is created, one waiter is woken so it tries to claim it.
 */
export interface JobWaiter {
  wake: () => void;
}

const waiters: JobWaiter[] = [];

export function addWaiter(waiter: JobWaiter): void {
  waiters.push(waiter);
}

export function removeWaiter(waiter: JobWaiter): void {
  const index = waiters.indexOf(waiter);
  if (index !== -1) waiters.splice(index, 1);
}

/** Wake the longest-waiting request (it stays in the list until it finishes). */
export function wakeOneWaiter(): void {
  waiters[0]?.wake();
}
