// Some protocol tests (V720 fake camera) run on real time; mocha's default 2 s is too short in headless Chrome.
config.set({ client: { mocha: { timeout: 30000 } } });
