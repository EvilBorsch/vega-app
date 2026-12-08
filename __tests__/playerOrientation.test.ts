import {
  getDeviceOrientationGroup,
  getPlayerOrientation,
} from '../src/lib/player/playerOrientation';

const local = {isTV: false, remote: false, autoRotate: false};

describe('player orientation', () => {
  it('defaults to landscape and allows either manual orientation', () => {
    expect(getPlayerOrientation(local)).toBe('landscape');
    expect(getPlayerOrientation({...local, manual: 'portrait_up'})).toBe('portrait_up');
    expect(getPlayerOrientation({...local, manual: 'landscape'})).toBe('landscape');
  });

  it('lets the source list follow the phone without rotating TVs or the remote screen', () => {
    // The source list used to stay landscape however the phone was turned.
    expect(getPlayerOrientation({...local, choosingSource: true})).toBe('default');
    expect(getPlayerOrientation({...local, choosingSource: true, manual: 'landscape'})).toBe('default');
    expect(getPlayerOrientation({...local, choosingSource: false})).toBe('landscape');
    expect(getPlayerOrientation({...local, remote: true, choosingSource: true})).toBe('portrait_up');
    expect(getPlayerOrientation({...local, isTV: true, choosingSource: true})).toBe('landscape');
  });

  it('supports auto-rotation and a manual override without rotating the TV or remote player', () => {
    const auto = {...local, autoRotate: true};
    expect(getPlayerOrientation(auto)).toBe('all');
    expect(getPlayerOrientation({...auto, manual: 'portrait_up'})).toBe('portrait_up');
    expect(getPlayerOrientation({...auto, remote: true, manual: 'landscape'})).toBe('portrait_up');
    expect(getPlayerOrientation({...auto, isTV: true, manual: 'portrait_up'})).toBe('landscape');
  });

  it('groups physical orientations and ignores unknown positions', () => {
    expect(getDeviceOrientationGroup('PORTRAIT')).toBe('portrait_up');
    expect(getDeviceOrientationGroup('LANDSCAPE-LEFT')).toBe('landscape');
    expect(getDeviceOrientationGroup('LANDSCAPE-RIGHT')).toBe('landscape');
    expect(getDeviceOrientationGroup('UNKNOWN')).toBeNull();
    expect(getDeviceOrientationGroup('FACE-UP')).toBeNull();
  });
});
