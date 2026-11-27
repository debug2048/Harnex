import { createServer } from 'node:net';
export { probeRuntimeReady } from './runtime-lifecycle.mjs';

/** Check bindability, rather than treating a refused/timed-out connection as a free port. */
export function runtimePortAvailable(port) {
  return new Promise((resolve, reject) => {
    const server = createServer(socket => socket.destroy());
    server.once('error', error => {
      if (error.code === 'EADDRINUSE' || error.code === 'EACCES') resolve(false);
      else reject(error);
    });
    server.listen({ host: '127.0.0.1', port, exclusive: true }, () => {
      server.close(error => error ? reject(error) : resolve(true));
    });
  });
}

/** A host keeps each reservation until the owning child exits, including its startup interval. */
export function createRuntimePortPool({ min = 8100, max = 8199, available = runtimePortAvailable } = {}) {
  const reserved = new Set();
  return {
    async reserve() {
      for (let port = min; port <= max; port++) {
        if (reserved.has(port)) continue;
        // Claim before the asynchronous check so concurrent launches cannot choose the same candidate.
        reserved.add(port);
        let held = true;
        const release = () => { if (held) { held = false; reserved.delete(port); } };
        try {
          if (await available(port)) return { port, release };
        } catch (error) { release(); throw error; }
        release();
      }
      throw new Error('no runtime port is available');
    },
  };
}
