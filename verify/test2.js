const mineflayer = require('mineflayer');

const HOST = '127.0.0.1';
const PORT = 25565;
const VERSION = process.env.BOT_VERSION || '1.21.11';

function make(name, delay, quitAt) {
  setTimeout(() => {
    const bot = mineflayer.createBot({
      host: HOST, port: PORT, username: name,
      version: VERSION, auth: 'offline', hideErrors: true,
    });

    const origWrite = bot._client.write.bind(bot._client);
    bot._client.write = (n, p) => {
      if (['position', 'position_look', 'look', 'flying', 'entity_action'].includes(n)) return;
      return origWrite(n, p);
    };

    bot._client.on('packet', (data, meta) => {
      if ((meta.name || '').includes('waypoint')) {
        const w = data.waypoint || {};
        console.log(`[${name}] << ${data.operation} >> uuid=${w.uuid} type=${w.type} data=${JSON.stringify(w.data)}`);
      }
    });

    bot.once('spawn', () => {
      bot.physics.enabled = false;
      console.log(`[${name}] spawned`);
    });
    bot.on('end', r => console.log(`[${name}] end:`, r));

    if (quitAt) {
      setTimeout(() => {
        console.log(`[${name}] quitting now`);
        bot.quit();
      }, quitAt);
    }
  }, delay);
}

make('Alpha', 1000, 0);
make('Beta', 5000, 16000);

setTimeout(() => process.exit(0), 32000);
