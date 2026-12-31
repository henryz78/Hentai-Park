import { request } from './api.js';

export async function translateContent(text: string, locale: string, signal: AbortSignal, progress?: (text: string, consumed: number) => void) {
  signal.throwIfAborted();
  const chunks: string[] = [];
  let segment = '';
  for (const point of text) {
    if (segment.length + point.length > 1000) {
      chunks.push(segment);
      segment = '';
    }
    segment += point;
  }
  if (segment) chunks.push(segment);
  let output = '', consumed = 0;
  for (const chunk of chunks) {
    const result = await request<{text: string}>('/api/v1/translate', {
      method: 'POST', body: JSON.stringify({text: chunk, locale, confirmed: true}), signal,
    });
    signal.throwIfAborted();
    output += result.text;
    consumed += chunk.length;
    progress?.(output, consumed);
  }
  return output;
}
