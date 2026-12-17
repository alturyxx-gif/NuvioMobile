// Builds shaders_kt.js from the Kotlin shader file so the harness runs the shipped GLSL.
const fs = require('fs');
const src = fs.readFileSync(process.argv[2], 'utf8');
let out = '';
for (const m of src.matchAll(/const val (\w+) = """([\s\S]*?)"""/g)) out += `const KT_${m[1]} = ${JSON.stringify(m[2])};\n`;
fs.writeFileSync(process.argv[3], out);
console.log('shaders:', [...src.matchAll(/const val (\w+) = """/g)].map(m => m[1]).join(' '));
