// Exchange one request with the kept driver. Vis runs this helper in the jail.
import fs from 'node:fs';
import path from 'node:path';

const [place, id, mode] = process.argv.slice(1);
const { O_RDONLY, O_WRONLY, O_NONBLOCK, O_NOFOLLOW } = fs.constants;
const flags = O_NONBLOCK | O_NOFOLLOW;
const pause = () => new Promise(resolve => setTimeout(resolve, 5));
function open(name, mode) {
  const fd = fs.openSync(path.join(place, name), mode | flags);
  if (!fs.fstatSync(fd).isFIFO()) throw new Error('Expected a REPL FIFO.');
  return fd;
}
function wouldBlock(error) {
  if (error.code !== 'EAGAIN' && error.code !== 'EWOULDBLOCK') throw error;
}

if (mode === 'interrupt') {
  fs.writeSync(open('interrupt', O_WRONLY), '!');
} else {
  const input = fs.readFileSync(0);
  let target;
  while (target === undefined) {
    try { target = open('requests', O_WRONLY); }
    catch (error) { if (error.code !== 'ENXIO') throw error; await pause(); }
  }
  const source = open('answers', O_RDONLY);
  for (let offset = 0; offset < input.length;) {
    try { offset += fs.writeSync(target, input, offset, input.length - offset); }
    catch (error) { wouldBlock(error); await pause(); }
  }
  const limit = 16 * 1024 * 1024;
  const chunk = Buffer.alloc(65536);
  let held = [], size = 0;
  messages: for (;;) {
    let read = 0;
    try { read = fs.readSync(source, chunk, 0, chunk.length); }
    catch (error) { wouldBlock(error); }
    if (!read) { await pause(); continue; }
    // Copy parts so the next read cannot overwrite them.
    const bytes = Buffer.from(chunk.subarray(0, read));
    for (let start = 0; start < read;) {
      const end = bytes.indexOf(10, start);
      const part = bytes.subarray(start, end < 0 ? read : end);
      size += part.length;
      if (size > limit) throw new Error('REPL response exceeds 16 MiB.');
      held.push(part);
      if (end < 0) break;
      const frame = Buffer.concat(held, size).toString('utf8');
      let answer;
      try { answer = JSON.parse(frame); } catch { /* Skip a partial or invalid frame. */ }
      if (answer?.id === id) { process.stdout.write(frame + '\n'); break messages; }
      held = []; size = 0; start = end + 1;
    }
  }
}
