// node load/chart.js results/<folder> > ../.github/benchmarks.svg
const fs = require('fs');
const folder = process.argv[2];
const read = file => fs.readFileSync(`${folder}/${file}`, 'utf8').trim().split(/\r?\n/).slice(1).map(line => line.split(','));
const median = values => values.map(Number).sort((a, b) => a - b)[Math.floor(values.length / 2)];
const names = {summer: 'Summer', spring: 'Spring Boot', quarkus: 'Quarkus', tomcat: 'Tomcat', netty: 'Netty', go: 'Go'};
const http = read('http.csv'), startup = read('startup.csv'), idle = read('idle.csv');
const of = value => Object.keys(names).map(s => [s, value(s)]).filter(([, v]) => !Number.isNaN(v) && v !== undefined);
const rps = test => of(s => Math.round(median(http.filter(r => r[1] === s && r[2] === test && r[3] === '64').map(r => r[4])) / 1000) * 1000);

const panels = [
    ['A small JSON answer', 'requests per second, more is better', rps('json'), true],
    ['One row from PostgreSQL', 'requests per second, more is better', rps('database'), true],
    ['From start to first answer', 'milliseconds, less is better', of(s => median(startup.filter(r => r[0] === s).map(r => r[1]))), false],
    ['Memory with 10,000 open connections', 'MB, less is better', of(s => Number(idle.find(r => r[0] === s)[2])), false]
];
const width = 860, column = 430, label = 88, longest = 250, row = 24, panel = 218;
let out = `<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 ${width} ${2 * panel}" width="${width}" height="${2 * panel}" role="img" aria-label="Summer compared with Spring Boot, Quarkus, Tomcat, Netty and Go">
<style>
text { font: 13px -apple-system, "Segoe UI", Helvetica, Arial, sans-serif; fill: #1f2328 }
.title { font-weight: 600; font-size: 14px }
.note { fill: #59636e; font-size: 12px }
.summer { fill: #e3242b }
.other { fill: #7d8590 }
.own { font-weight: 600 }
.back { fill: #ffffff }
@media (prefers-color-scheme: dark) { .back { fill: #0d1117 } text { fill: #f0f6fc } .note { fill: #9198a1 } }
</style>
<rect class="back" width="${width}" height="${2 * panel}" rx="8"/>
`;
panels.forEach(([title, note, values, more], p) => {
    const x = (p % 2) * column + 8, y = Math.floor(p / 2) * panel + 20;
    const top = Math.max(...values.map(v => v[1]));
    values.sort((a, b) => more ? b[1] - a[1] : a[1] - b[1]);
    out += `<text class="title" x="${x}" y="${y}">${title}</text>\n<text class="note" x="${x}" y="${y + 17}">${note}</text>\n`;
    values.forEach(([server, value], i) => {
        const at = y + 30 + i * row, long = Math.max(2, value / top * longest), r = Math.min(4, long / 2);
        const own = server === 'summer' ? ' class="own"' : '';
        out += `<text${own} x="${x + label - 8}" y="${at + 13}" text-anchor="end">${names[server]}</text>`
            + `<path class="${server === 'summer' ? 'summer' : 'other'}" d="M${x + label} ${at}h${(long - r).toFixed(1)}a${r} ${r} 0 0 1 ${r} ${r}v${16 - 2 * r}a${r} ${r} 0 0 1 -${r} ${r}h-${(long - r).toFixed(1)}z"/>`
            + `<text${own} x="${(x + label + long + 6).toFixed(1)}" y="${at + 13}">${value.toLocaleString('en-US')}</text>\n`;
    });
});
console.log(out + '</svg>');
