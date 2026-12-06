const mineflayer = require('mineflayer');

// 验证 UPDATE：Beta 向前移动，Alpha 应连续收到坐标变化的 waypoint 包。
const HOST = process.env.BOT_HOST || '127.0.0.1';
const PORT = Number(process.env.BOT_PORT || 25565);
const VERSION = process.env.BOT_VERSION || '1.21.6';

const hits = [];

function make(name, delay) {
  setTimeout(() => {
    const bot = mineflayer.createBot({
      host: HOST, port: PORT, username: name,
      version: VERSION, auth: 'offline',
      hideErrors: true,
    });

    bot._client.on('packet', (data, meta) => {
      const n = meta.name || '';
      if (n.includes('waypoint')) {
        hits.push({ name, op: data.operation });
        console.log(`[${name}] << ${data.operation} >>`, JSON.stringify(data.waypoint && data.waypoint.data));
      }
    });

    bot.once('spawn', () => {
      console.log(`[${name}] spawned at`, bot.entity.position.toString());
      if (name === 'Beta') {
        setTimeout(() => {
          bot.setControlState('forward', true);
          console.log('[Beta] moving forward');
          setTimeout(() => bot.setControlState('forward', false), 4000);
        }, 2000);
      }
    });
    bot.on('error', e => console.log(`[${name}] error:`, e.message));
    bot.on('end', r => console.log(`[${name}] end:`, r));
  }, delay);
}

make('Alpha', 1000);
make('Beta', 5000);

setTimeout(() => {
  console.log('=== SUMMARY ===');
  console.log('packets:', hits.length,
    'track:', hits.filter(h => h.op === 'track').length,
    'update:', hits.filter(h => h.op === 'update').length,
    'untrack:', hits.filter(h => h.op === 'untrack').length);
  process.exit(0);
}, Number(process.env.BOT_MS || 30000));
