// node load/summary.js results/<folder>: the median of the rounds, and how far they lie apart
const fs = require('fs');
const folder = process.argv[2];
const read = file => fs.readFileSync(`${folder}/${file}`, 'utf8').trim().split(/\r?\n/).slice(1).map(line => line.split(','));
const median = values => values.map(Number).sort((a, b) => a - b)[Math.floor(values.length / 2)];
const group = (rows, key) => rows.reduce((all, row) => {
    (all[key(row)] ??= []).push(row);
    return all;
}, {});

console.log('| Test | Server | Requests/s | lowest to highest | p50 ms | p99 ms | CPU µs per request | Memory MB |');
console.log('|---|---|--:|--:|--:|--:|--:|--:|');
const rows = Object.values(group(read('http.csv'), r => `${r[2]} ${r[3]} ${r[1]}`)).map(rounds => {
    const at = i => median(rounds.map(r => r[i]));
    const rps = rounds.map(r => Number(r[4]));
    const ms = i => rounds[0][i] ? (at(i) / 1000).toFixed(1) : '';
    return {test: `${rounds[0][2]}, ${rounds[0][3]}`, line: [rounds[0][1], at(4), `${Math.min(...rps)} to ${Math.max(...rps)}`, ms(5), ms(6), at(7), at(9)]};
});
for (const [test, lines] of Object.entries(group(rows, r => r.test))) {
    lines.sort((a, b) => b.line[1] - a.line[1]).forEach(l => console.log(`| ${test} | ${l.line.join(' | ')} |`));
}

console.log('\n| Server | Start, ms | Memory after the start, MB | after some load, MB | with 10,000 open connections, MB |');
console.log('|---|--:|--:|--:|--:|');
const idle = Object.fromEntries(read('idle.csv').map(r => [r[0], r]));
for (const [server, starts] of Object.entries(group(read('startup.csv'), r => r[0]))) {
    console.log(`| ${server} | ${median(starts.map(s => s[1]))} | ${median(starts.map(s => s[2]))} | ${idle[server][1]} | ${idle[server][2]} |`);
}
