// Keep 240 ms before voice onset so brief words like “yes” aren't clipped.
export class Turns {
  constructor(sampleRate) {
    this.limit = Math.min(900, Math.floor(950000 / (sampleRate / 50)));
    this.reset();
  }

  reset() {
    this.frames = [];
    this.loud = this.quiet = 0;
    this.started = false;
  }

  push(frame, playing) {
    let power = 0;
    for (const sample of frame) power += sample * sample;
    const voiced = Math.sqrt(power / frame.length) > (playing ? 0.045 : 0.016);
    this.frames.push(frame);
    if (!this.started) {
      if (this.frames.length > 12) this.frames.shift();
      this.loud = voiced ? this.loud + 1 : 0;
      if (this.loud === 4) {
        this.started = true;
        return "start";
      }
    } else {
      this.quiet = voiced ? 0 : this.quiet + 1;
      if (this.frames.length >= this.limit) {
        this.reset();
        return "too-long";
      }
      if (this.quiet >= 32) {
        const frames = this.frames;
        this.reset();
        return frames;
      }
    }
  }
}

export function wave(frames, sampleRate) {
  const size = frames.length * frames[0].length * 2;
  const bytes = new ArrayBuffer(size + 44);
  const view = new DataView(bytes);
  const label = (offset, value) => {
    for (let i = 0; i < value.length; i++)
      view.setUint8(offset + i, value.charCodeAt(i));
  };
  label(0, "RIFF");
  view.setUint32(4, size + 36, true);
  label(8, "WAVEfmt ");
  view.setUint32(16, 16, true);
  view.setUint16(20, 1, true);
  view.setUint16(22, 1, true);
  view.setUint32(24, sampleRate, true);
  view.setUint32(28, sampleRate * 2, true);
  view.setUint16(32, 2, true);
  view.setUint16(34, 16, true);
  label(36, "data");
  view.setUint32(40, size, true);
  let offset = 44;
  for (const frame of frames) {
    for (const sample of frame) {
      view.setInt16(offset, Math.max(-1, Math.min(1, sample)) * 32767, true);
      offset += 2;
    }
  }
  return new Blob([bytes], { type: "audio/wav" });
}
