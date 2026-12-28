import { Platform } from 'react-native';

jest.mock('react-native-nitro-modules', () => ({
  NitroModules: {
    createHybridObject: jest.fn(() => ({
      getOutputLatency: jest.fn(() => 0.01),
      getInputLatency: jest.fn(() => 0.01),
      getCategoryCompatibleInputs: jest.fn(() => []),
      getCurrentInputRoutes: jest.fn(() => []),
      getCurrentOutputRoutes: jest.fn(() => []),
      isWiredHeadphonesConnected: jest.fn(() => false),
      isBluetoothHeadphonesConnected: jest.fn(() => false),
      getSystemVolume: jest.fn(() => 0.5),
      setSystemVolume: jest.fn(async () => {}),
      activate: jest.fn(async () => {}),
      deactivate: jest.fn(async () => {}),
      isActive: jest.fn(() => false),
      addInterruptionListener: jest.fn(() => 1),
      removeInterruptionListener: jest.fn(),
      addRouteChangeListener: jest.fn(() => 2),
      removeRouteChangeListener: jest.fn(),
      addVolumeListener: jest.fn(() => 3),
      removeVolumeListener: jest.fn(),
      forceOutputToSpeaker: jest.fn(),
      cancelForcedOutputToSpeaker: jest.fn(),
      setOutputMuted: jest.fn(async () => {}),
      getAudioSessionStatusIOS: jest.fn(() => undefined),
      configureAudioSession: jest.fn(async () => {}),
      getAudioManagerStatusAndroid: jest.fn(() => undefined),
      configureAudioManager: jest.fn(),
    })),
  },
}));

import {
  AudioContentTypes,
  AudioFocusGainTypes,
  AudioManagerHybridObject,
  AudioSessionCategory,
  AudioSessionCategoryOptions,
  AudioSessionMode,
  AudioUsages,
  addListener,
  configureAudio,
  setOutputMuted,
} from '../index';

describe('react-native-nitro-audio-manager', () => {
  beforeEach(() => {
    jest.clearAllMocks();
  });

  it('awaits configureAudioSession on iOS and skips Android config', async () => {
    Platform.OS = 'ios';

    await configureAudio({
      ios: {
        category: AudioSessionCategory.PlayAndRecord,
        mode: AudioSessionMode.Default,
        categoryOptions: [
          AudioSessionCategoryOptions.BluetoothHighQualityRecording,
          AudioSessionCategoryOptions.AllowBluetoothHFP,
        ],
      },
      android: {
        focusGain: AudioFocusGainTypes.GainTransient,
        usage: AudioUsages.VoiceCommunication,
        contentType: AudioContentTypes.Speech,
        willPauseWhenDucked: false,
        acceptsDelayedFocusGain: false,
      },
    });

    expect(
      AudioManagerHybridObject.configureAudioSession
    ).toHaveBeenCalledTimes(1);
    expect(AudioManagerHybridObject.configureAudioSession).toHaveBeenCalledWith(
      'PlayAndRecord',
      'Default',
      'Default',
      ['BluetoothHighQualityRecording', 'AllowBluetoothHFP'],
      false,
      false,
      false,
      false,
      expect.any(Function)
    );
    expect(
      AudioManagerHybridObject.configureAudioManager
    ).not.toHaveBeenCalled();
  });

  it('calls configureAudioManager on Android and skips iOS configureAudioSession', async () => {
    Platform.OS = 'android';

    await configureAudio({
      ios: {
        category: AudioSessionCategory.Playback,
        mode: AudioSessionMode.ShortFormVideo,
      },
      android: {
        focusGain: AudioFocusGainTypes.GainTransientMayDuck,
        usage: AudioUsages.Media,
        contentType: AudioContentTypes.Movie,
        willPauseWhenDucked: true,
        acceptsDelayedFocusGain: false,
      },
    });

    expect(AudioManagerHybridObject.configureAudioManager).toHaveBeenCalledWith(
      'GainTransientMayDuck',
      'Media',
      'Movie',
      true,
      false
    );
    expect(
      AudioManagerHybridObject.configureAudioSession
    ).not.toHaveBeenCalled();
  });

  it('setOutputMuted delegates to native on iOS and is a no-op on Android', async () => {
    Platform.OS = 'ios';
    await setOutputMuted(true);
    expect(AudioManagerHybridObject.setOutputMuted).toHaveBeenCalledWith(
      true,
      expect.any(Function)
    );

    jest.clearAllMocks();
    Platform.OS = 'android';
    await setOutputMuted(false);
    expect(AudioManagerHybridObject.setOutputMuted).not.toHaveBeenCalled();
  });

  it('addListener("volume") returns a working unsubscribe callback', () => {
    const unsub = addListener('volume', jest.fn());
    expect(AudioManagerHybridObject.addVolumeListener).toHaveBeenCalledTimes(1);
    unsub();
    expect(AudioManagerHybridObject.removeVolumeListener).toHaveBeenCalledWith(
      3
    );
  });
});
