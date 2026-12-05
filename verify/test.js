const mineflayer = require('mineflayer');

const HOST = '127.0.0.1';
const PORT = 25565;
const VERSION = process.env.BOT_VERSION || '1.21.11';
const DURATION = Number(process.env.BOT_MS || 40000);
const DROP_MOVE = process.env.DROP_MOVE !== '0';

const hits = [];

function make(name, delay) {
  setTimeout(() => {
    const bot = mineflayer.createBot({
      host: HOST, port: PORT, username: name,
      version: VERSION, auth: 'offline',
      hideErrors: true,
    });

    // 不主动发移动包：26.1/1.21.11 -> 26.3 的 move 包 Via 翻译不完整，会被服务端踢
    const origWrite = bot._client.write.bind(bot._client);
    bot._client.write = (packetName, params) => {
      if (DROP_MOVE && ['position', 'position_look', 'look', 'flying', 'entity_action'].includes(packetName)) {
        return;
      }
      return origWrite(packetName, params);
    };

    bot._client.on('packet', (data, meta) => {
      const n = meta.name || '';
      if (n.includes('waypoint')) {
        hits.push({ name, packet: n, data });
        console.log(`[${name}] << ${n} >>`, JSON.stringify(data));
      }
    });

    bot.once('spawn', () => {
      bot.physics.enabled = false;
      console.log(`[${name}] spawned at`, bot.entity.position.toString());
    });
    bot.on('error', e => console.log(`[${name}] error:`, e.message));
    bot.on('end', r => console.log(`[${name}] end:`, r));
  }, delay);
}

make('Alpha', 1000);
make('Beta', 6000);

setTimeout(() => {
  console.log('=== SUMMARY ===');
  console.log('waypoint packets captured:', hits.length);
  process.exit(0);
}, DURATION);
