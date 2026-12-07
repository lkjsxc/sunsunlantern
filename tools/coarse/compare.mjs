import fs from 'node:fs';
import path from 'node:path';

const root = process.argv[2] ?? '/home/coder/.local/state/crew-m3/reports/sunsunlantern-coarse-law-1207/worker';
const csv = name => {
  const [header, ...lines] = fs.readFileSync(name, 'utf8').trim().split(/\r?\n/);
  const columns = header.split(',');
  return lines.filter(Boolean).map(line => Object.fromEntries(line.split(',').map((value, i) => [columns[i], value])));
};
const arms = ['baseline', 'e11d51c', 'candidate'];
const rows = Object.fromEntries(arms.map(arm => [arm, csv(path.join(root, arm, 'near.csv'))]));
const fields = ['scenario','quality','take','key','witness','distance'];
const id = row => fields.map(field => row[field]).join('|');
const index = Object.fromEntries(arms.map(arm => [arm, new Map(rows[arm].map(row => [id(row), row]))]));
const channels = ['r','g','b'];
const components = ['directional','sky','emitter','bounce1','higher','sum','albedo','surface'];
const componentFields = components.flatMap(component => channels.map(channel => component + '_' + channel));
const parity = {rows: rows.candidate.length, fullCandidateVsE11: 0, transportVsBaseline: 0, nearComponentMismatches: 0};
const mismatches = [];
for (const row of rows.candidate) {
  const baseline = index.baseline.get(id(row));
  const before = index.e11d51c.get(id(row));
  if (!baseline || !before) throw Error('Missing matched near row ' + id(row));
  const sameFull = row.full_sha256 === before.full_sha256;
  const sameTransport = row.transport_sha256 === before.transport_sha256
    && row.transport_sha256 === baseline.transport_sha256;
  const sameComponents = componentFields.every(field => row[field] === baseline[field] && row[field] === before[field]);
  parity.fullCandidateVsE11 += +sameFull;
  parity.transportVsBaseline += +sameTransport;
  parity.nearComponentMismatches += +!sameComponents;
  if (!sameFull || !sameTransport || !sameComponents) mismatches.push({id:id(row), sameFull, sameTransport, sameComponents});
}
if (rows.baseline.length !== rows.candidate.length || rows.e11d51c.length !== rows.candidate.length)
  throw Error('Arm row counts differ');
fs.writeFileSync(path.join(root,'near-parity.json'), JSON.stringify({parity,mismatches},null,2)+'\n');

const coarse = csv(path.join(root,'candidate','coarse.csv'));
if (coarse.length !== rows.candidate.length) throw Error('Missing candidate coarse measurements; compile CoarseField explicitly');
const y = (row, component) => .2126*Number(row[component+'_r']) + .7152*Number(row[component+'_g']) + .0722*Number(row[component+'_b']);
const errors = coarse.map(row => {
  const target = index.e11d51c.get(id({...row,distance:'6'}));
  if (!target || target.present !== 'true' || row.present !== 'true') throw Error('Missing receiver target');
  const result = Object.fromEntries(['scenario','quality','take','key','tick','witness','distance'].map(key => [key,row[key]]));
  for (const component of ['directional','sky','emitter','bounce1','higher','sum','surface']) {
    const expected = y(target,component), actual = y(row,component);
    result[component+'_target_y'] = expected;
    result[component+'_coarse_y'] = actual;
    result[component+'_error_y'] = actual-expected;
    result[component+'_relative_error'] = Math.abs(expected)>1e-12 ? (actual-expected)/expected : '';
  }
  return result;
});
function writeCsv(filename, data) {
  if (!data.length) return;
  const columns = Object.keys(data[0]);
  fs.writeFileSync(path.join(root,filename),[columns.join(','),...data.map(row=>columns.map(key=>row[key]).join(','))].join('\n')+'\n');
}
writeCsv('receiver-errors.csv',errors);

const median = values => {
  const sorted = [...values].sort((a,b)=>a-b);
  const at = (sorted.length-1)/2;
  return (sorted[Math.floor(at)]+sorted[Math.ceil(at)])/2;
};
const percentile = (values,p) => [...values].sort((a,b)=>a-b)[Math.ceil(values.length*p)-1];
const timings = [];
for (const arm of arms) for (const quality of ['FAST','FULL']) for (const scenario of ['day','night'])
  for (const take of ['0','1']) for (const phase of ['cold','warm']) {
    const selected = rows[arm].filter(row=>row.quality===quality && row.scenario===scenario && row.take===take
      && row.witness==='roof' && row.distance==='6' && (phase==='cold'?row.key==='0':row.key!=='0'));
    const values=selected.map(row=>+row.worker_ms);
    timings.push({arm,route:'near_roof_6',quality,scenario,take,phase,count:values.length,
      p50_ms:median(values),p95_ms:percentile(values,.95),p99_ms:percentile(values,.99),
      peak_solver_bytes:Math.max(...selected.map(row=>+row.solver_bytes)),snapshot_bytes:0,
      median_primary_rays:median(selected.map(row=>+row.primary_rays)),median_visibility_rays:median(selected.map(row=>+row.visibility_rays))});
  }
for (const quality of ['FAST','FULL']) for (const scenario of ['day','night']) for (const take of ['0','1'])
  for (const phase of ['cold','warm']) {
    const selected=coarse.filter(row=>row.quality===quality && row.scenario===scenario && row.take===take
      && row.witness==='roof' && row.distance==='6' && (phase==='cold'?row.key==='0':row.key!=='0'));
    const values=selected.map(row=>+row.worker_ms);
    timings.push({arm:'candidate',route:'coarse_added',quality,scenario,take,phase,count:values.length,
      p50_ms:median(values),p95_ms:percentile(values,.95),p99_ms:percentile(values,.99),
      peak_solver_bytes:Math.max(...selected.map(row=>+row.solver_bytes)),
      snapshot_bytes:Math.max(...selected.map(row=>+row.snapshot_bytes)),
      median_primary_rays:median(selected.map(row=>+row.primary_rays)),median_visibility_rays:median(selected.map(row=>+row.visibility_rays))});
  }
writeCsv('worker-summary.csv',timings);

const cameraGroups=new Map();
for (const row of coarse) {
  const key=['scenario','quality','take','key','witness'].map(k=>row[k]).join('|');
  const current=cameraGroups.get(key)??[];
  current.push(row);cameraGroups.set(key,current);
}
let distanceDifference=0;
for (const group of cameraGroups.values()) {
  if(group.length!==4)throw Error('Missing distances');
  for(const row of group)for(const field of componentFields)
    distanceDifference=Math.max(distanceDifference,Math.abs(+row[field]- +group[0][field]));
}
const controls=csv(path.join(root,'candidate','controls.csv'));
const validations=[];
for(const quality of ['FAST','FULL'])for(const route of ['near','coarse']){
  const find=(witness,closed)=>controls.find(row=>row.quality===quality && row.route===route
    && row.witness===witness && row.door_closed===String(closed));
  const open=find('doorway_bounce',false),closed=find('doorway_bounce',true);
  const blocked=find('torch_blocked',false),lit=find('torch_lit',false);
  if (!open || !closed || !blocked || !lit) throw Error('Missing synthetic control rows for '+quality+' '+route);
  const result={quality,route,door_open_primary:y(open,'emitter'),door_open_bounce:y(open,'bounce1')+y(open,'higher'),
    door_closed_sum:y(closed,'sum'),blocked_emitter:y(blocked,'emitter'),lit_emitter:y(lit,'emitter')};
  validations.push(result);
  if(result.door_open_bounce<=0 || result.door_closed_sum!==0 || Math.abs(result.blocked_emitter)>1e-8 || result.lit_emitter<=0)
    throw Error('Synthetic control failed '+JSON.stringify(result));
}
const skyRoof=[];
for(const quality of ['FAST','FULL']) for(const witness of ['sky','roof','torch_blocked','torch_lit','doorway_bounce']){
  const row=errors.find(row=>row.scenario==='day' && row.quality===quality && row.take==='0' && row.key==='0'
    && row.witness===witness && row.distance==='6');
  skyRoof.push(row);
}
const summary={provenance:'Synthetic loader-independent CPU probe. Not Minecraft captures or GPU/frame/visible-latency evidence.',
  parity,coarseRows:coarse.length,fixedBoundsReceiverGroups:cameraGroups.size,fixedBoundsMaxDistanceDifference:distanceDifference,
  coarseGroups:Math.max(...coarse.map(row=>+row.groups)),coarseFaces:Math.max(...coarse.map(row=>+row.faces)),
  controls:validations,dayKey0Receivers:skyRoof,timings};
fs.writeFileSync(path.join(root,'summary.json'),JSON.stringify(summary,null,2)+'\n');
console.log(JSON.stringify({parity,coarseRows:coarse.length,fixedBoundsMaxDistanceDifference:distanceDifference,
  groups:summary.coarseGroups,faces:summary.coarseFaces,controls:validations},null,2));
if(mismatches.length)process.exitCode=1;
