export type ManualPlayerOrientation = 'portrait_up' | 'landscape';
export type PlayerScreenOrientation = ManualPlayerOrientation | 'all' | 'default';

/**
 * The player screen's orientation, applied as its react-native-screens option:
 * TVs stay landscape, the remote screen stays portrait, the source list follows
 * the phone, and local playback honors manual rotation or the auto-rotate setting.
 */
export function getPlayerOrientation({
  isTV,
  remote,
  autoRotate,
  manual,
  choosingSource = false,
}: {
  isTV: boolean;
  remote: boolean;
  autoRotate: boolean;
  manual?: ManualPlayerOrientation | null;
  choosingSource?: boolean;
}): PlayerScreenOrientation {
  if (isTV) return 'landscape';
  if (remote) return 'portrait_up';
  if (choosingSource) return 'default';
  return manual ?? (autoRotate ? 'all' : 'landscape');
}

export function getDeviceOrientationGroup(orientation: string): ManualPlayerOrientation | null {
  if (orientation.startsWith('PORTRAIT')) return 'portrait_up';
  if (orientation.startsWith('LANDSCAPE')) return 'landscape';
  return null;
}
