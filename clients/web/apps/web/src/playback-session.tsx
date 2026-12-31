import { createContext, useContext, useLayoutEffect, useRef, useState, type ReactNode } from 'react';

type Sound = { volume: number; muted: boolean };
type Session = {
  sound: { current: Sound | undefined };
  auto: boolean;
  setAuto: (value: boolean) => void;
  clean: boolean;
  setClean: (value: boolean) => void;
};
const Playback = createContext<Session | null>(null);

// One session spans player replacements, never another tab, work or account.
export function PlaybackSession({children}: {children: ReactNode}) {
  const sound = useRef<Sound | undefined>(undefined);
  const [auto, setAuto] = useState(true);
  const [clean, setClean] = useState(false);
  useLayoutEffect(() => {
    const clear = () => {
      sound.current = undefined;
      setClean(false);
      setAuto(true);
    };
    window.addEventListener('hp:session-rotated', clear);
    return () => window.removeEventListener('hp:session-rotated', clear);
  }, []);
  return <Playback.Provider value={{sound,auto,setAuto,clean,setClean}}>{children}</Playback.Provider>;
}

export const usePlaybackSession = () => useContext(Playback);

export function useSessionSound(media: HTMLMediaElement | null, active: boolean) {
  const sound = usePlaybackSession()?.sound;
  useLayoutEffect(() => {
    if (!active || !media || !sound) return;
    const remember = () => { sound.current = { volume: media.volume, muted: media.muted }; };
    if (sound.current) {
      media.muted = sound.current.muted;
      media.volume = sound.current.volume;
    }
    media.addEventListener('volumechange', remember);
    return () => {
      media.removeEventListener('volumechange', remember);
    };
  }, [media,active,sound]);
}
