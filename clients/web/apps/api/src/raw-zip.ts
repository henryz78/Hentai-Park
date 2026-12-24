import { Readable } from 'node:stream';
import { crc32 } from 'node:zlib';

export type ArchiveEntry = { name: string; size?: number; chunks: () => AsyncIterable<Buffer> | Iterable<Buffer> };
type Entry = ArchiveEntry & { size: number };
const tooLarge = () => Object.assign(new Error('EXPORT_TOO_LARGE'), { code:'EXPORT_TOO_LARGE', statusCode:413, publicError:true });
const changed = () => Object.assign(new Error('OFFLINE_FILE_CHANGED'), { code:'OFFLINE_FILE_CHANGED', statusCode:409, publicError:true });

// STORE + ZIP32: exclude sentinel values reserved for ZIP64; count directory bytes before reading files.
export function checkRawZipBudget(sizes: readonly number[]) {
  if (sizes.length >= 0xffff || sizes.some(n => !Number.isSafeInteger(n) || n < 0) ||
      sizes.reduce((sum, n) => sum + n + 30 + 16 + 46, 22) >= 0xffffffff) throw tooLarge();
}

export function streamRawZip(entries: readonly Entry[]) {
  checkRawZipBudget(entries.map(e => e.size));
  let length = 22, directory = 0;
  for (const entry of entries) {
    const nameLength = Buffer.byteLength(entry.name);
    if (!nameLength || nameLength > 0xffff) throw tooLarge();
    directory += 46 + nameLength;
    length += 30 + nameLength + entry.size + 16 + 46 + nameLength;
  }
  if (length >= 0xffffffff || directory > 16 * 1024 * 1024) throw tooLarge();
  return { length, stream: Readable.from(archiveChunks(entries), { objectMode: false }) };
}

// Data descriptors allow generated entries (PDF volumes) to arrive without a
// known length. Keep only central directory records once an entry is written.
export async function* archiveChunks(entries: Iterable<ArchiveEntry>) {
  let localBytes = 0, directoryBytes = 0;
  const plan: Array<{ name: Buffer; size: number; offset: number; crc: number }> = [];
  for (const entry of entries) {
    const name = Buffer.from(entry.name);
    if (!name.length || name.length > 0xffff || plan.length + 1 >= 0xffff) throw tooLarge();
    directoryBytes += 46 + name.length;
    if (directoryBytes > 16 * 1024 * 1024) throw tooLarge();
    const e = { name, size: 0, offset: localBytes, crc: 0 };
    const header = Buffer.alloc(30);
    header.writeUInt32LE(0x04034b50, 0); header.writeUInt16LE(20, 4);
    header.writeUInt16LE(0x0808, 6); header.writeUInt16LE(e.name.length, 26);
    yield header; yield e.name;
    let count = 0, crc = 0;
    for await (const chunk of entry.chunks()) {
      count += chunk.length;
      if (entry.size != null && count > entry.size) throw changed();
      if (localBytes + 30 + name.length + count + 16 + directoryBytes + 22 >= 0xffffffff) throw tooLarge();
      crc = crc32(chunk, crc);
      yield chunk;
    }
    if (entry.size != null && count !== entry.size) throw changed();
    localBytes += 30 + name.length + count + 16;
    e.size = count;
    plan.push(e);
    e.crc = crc;
    const descriptor = Buffer.alloc(16);
    descriptor.writeUInt32LE(0x08074b50, 0); descriptor.writeUInt32LE(crc, 4);
    descriptor.writeUInt32LE(count, 8); descriptor.writeUInt32LE(count, 12);
    yield descriptor;
  }
  for (const e of plan) {
    const central = Buffer.alloc(46);
    central.writeUInt32LE(0x02014b50, 0); central.writeUInt16LE(20, 4); central.writeUInt16LE(20, 6);
    central.writeUInt16LE(0x0808, 8); central.writeUInt32LE(e.crc, 16);
    central.writeUInt32LE(e.size, 20); central.writeUInt32LE(e.size, 24);
    central.writeUInt16LE(e.name.length, 28); central.writeUInt32LE(e.offset, 42);
    yield central; yield e.name;
  }
  const end = Buffer.alloc(22);
  end.writeUInt32LE(0x06054b50, 0); end.writeUInt16LE(plan.length, 8); end.writeUInt16LE(plan.length, 10);
  end.writeUInt32LE(directoryBytes, 12); end.writeUInt32LE(localBytes, 16);
  yield end;
}
