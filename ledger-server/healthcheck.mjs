import {config} from './config.mjs';

const {host, port} = config;
const address = host === '0.0.0.0' ? '127.0.0.1' : host === '::' ? '::1' : host;
const hostname = address.includes(':') ? `[${address}]` : address;

try {
  const response = await fetch(`http://${hostname}:${port}/api/health`, {signal: AbortSignal.timeout(4000)});
  if (!response.ok) process.exitCode = 1;
} catch {
  process.exitCode = 1;
}
