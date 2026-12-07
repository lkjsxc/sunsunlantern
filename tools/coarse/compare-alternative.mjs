import fs from 'node:fs';
import path from 'node:path';
const root=process.argv[2]??'/home/coder/.local/state/crew-m3/reports/sunsunlantern-coarse-law-1207/worker';
function csv(file){const [header,...lines]=fs.readFileSync(file,'utf8').trim().split(/\r?\n/);const cols=header.split(',');return lines.filter(Boolean).map(line=>Object.fromEntries(line.split(',').map((value,i)=>[cols[i],value])));}
const rows=Object.fromEntries(['candidate','occupancy'].map(arm=>[arm,csv(path.join(root,arm,'coarse.csv'))]));
const near=csv(path.join(root,'e11d51c','near.csv'));
const id=row=>['scenario','quality','take','key','witness','distance'].map(key=>row[key]).join('|');
const targets=new Map(near.map(row=>[id(row),row]));
const y=(row,c)=>.2126*Number(row[c+'_r'])+.7152*Number(row[c+'_g'])+.0722*Number(row[c+'_b']);
const median=values=>{const s=[...values].sort((a,b)=>a-b),m=(s.length-1)/2;return(s[Math.floor(m)]+s[Math.ceil(m)])/2;};
const receiver=[];
for(const quality of ['FAST','FULL'])for(const witness of ['sky','roof','torch_blocked','torch_lit','doorway_bounce']){
 const first=rows.candidate.find(r=>r.scenario==='day'&&r.quality===quality&&r.witness===witness&&r.distance==='6'&&r.take==='0'&&r.key==='0');
 const target=targets.get(id(first));
 const alt=rows.occupancy.find(r=>id(r)===id(first));
 if(!target||!alt)throw Error('missing matched receiver');
 receiver.push({quality,witness,target_y:y(target,'sum'),candidate_y:y(first,'sum'),occupancy_y:y(alt,'sum'),
  candidate_abs_error:Math.abs(y(first,'sum')-y(target,'sum')),occupancy_abs_error:Math.abs(y(alt,'sum')-y(target,'sum')),
  candidate_bounce:y(first,'bounce1')+y(first,'higher'),occupancy_bounce:y(alt,'bounce1')+y(alt,'higher'),
  candidate_sky:y(first,'sky'),occupancy_sky:y(alt,'sky'),candidate_primary:y(first,'directional')+y(first,'emitter'),
  occupancy_primary:y(alt,'directional')+y(alt,'emitter')});
}
const timings=[];
for(const arm of ['candidate','occupancy'])for(const quality of ['FAST','FULL'])for(const scenario of ['day','night'])
 for(const take of ['0','1'])for(const phase of ['cold','warm']){
 const r=rows[arm].filter(r=>r.quality===quality&&r.scenario===scenario&&r.take===take&&r.witness==='roof'&&r.distance==='6'&&(phase==='cold'?r.key==='0':r.key!=='0'));
 timings.push({arm,quality,scenario,take,phase,p50_ms:median(r.map(r=>+r.worker_ms)),groups:+r[0].groups,faces:+r[0].faces,
  solver_bytes:Math.max(...r.map(r=>+r.solver_bytes)),snapshot_bytes:Math.max(...r.map(r=>+r.snapshot_bytes)),
  primary_rays:median(r.map(r=>+r.primary_rays)),visibility_rays:median(r.map(r=>+r.visibility_rays))});
}
const meanErrors=[];
for(const arm of ['candidate','occupancy'])for(const quality of ['FAST','FULL'])for(const witness of ['sky','roof','torch_blocked','torch_lit','doorway_bounce']){
 const selected=rows[arm].filter(r=>r.quality===quality&&r.witness===witness&&r.distance==='6');
 const errors=selected.map(r=>Math.abs(y(r,'sum')-y(targets.get(id(r)),'sum')));
 meanErrors.push({arm,quality,witness,mean_absolute_y:errors.reduce((a,b)=>a+b,0)/errors.length,max_absolute_y:Math.max(...errors)});
}
const controls=csv(path.join(root,'occupancy','controls.csv')).filter(r=>r.route==='coarse');
for(const r of controls){
 if(r.witness==='torch_blocked'&&Math.abs(y(r,'emitter'))>1e-8)throw Error('alternative emitter leak');
 if(r.witness==='doorway_bounce'&&r.door_closed==='true'&&y(r,'sum')!==0)throw Error('alternative sealed-room leak');
 if(r.witness==='doorway_bounce'&&r.door_closed==='false'&&y(r,'bounce1')+y(r,'higher')<=0)throw Error('alternative lost bounce');
}
const summary={definition:'18 original voxel classifications: tangent offsets -1,0,1; outward normal offset 0,1 from adjacent air. Supporting receiver plane behind the face is excluded. AIR/known blocking/UNKNOWN form a 36-bit signature. Connected patches split when signatures differ.',receiver,timings,meanErrors};
fs.writeFileSync(path.join(root,'occupancy','comparison.json'),JSON.stringify(summary,null,2)+'\n');
const p=x=>Number(x).toPrecision(8),f=x=>Number(x).toFixed(3);
let report='# Isolated front-occupancy grouping alternative\n\n';
report+='Only the isolated source copy under build/coarse-occupancy was changed; production was not edited.\n\n'+summary.definition+'\n\n';
report+='The actual doorway receiver is (31,160,3); its existing representative is (30,160,2). Neither has an immediate blocker in this footprint, so this signature does not split that receiver group. Any change there comes from refined donor groups.\n\n';
report+='## Day key 0, close near target\n\n| Tier | Receiver | Near Y | Existing coarse Y | Alternative Y | Existing absolute error | Alternative absolute error |\n| --- | --- | ---: | ---: | ---: | ---: | ---: |\n';
for(const r of receiver)report+=`| ${r.quality} | ${r.witness} | ${p(r.target_y)} | ${p(r.candidate_y)} | ${p(r.occupancy_y)} | ${p(r.candidate_abs_error)} | ${p(r.occupancy_abs_error)} |\n`;
report+='\n## Day worker cost\n\n| Tier/take | Existing cold ms | Alternative cold ms | Existing warm p50 ms | Alternative warm p50 ms |\n| --- | ---: | ---: | ---: | ---: |\n';
const get=(arm,q,t,phase)=>timings.find(r=>r.arm===arm&&r.quality===q&&r.take===String(t)&&r.scenario==='day'&&r.phase===phase);
for(const q of ['FAST','FULL'])for(const t of [0,1])report+=`| ${q}/${t} | ${f(get('candidate',q,t,'cold').p50_ms)} | ${f(get('occupancy',q,t,'cold').p50_ms)} | ${f(get('candidate',q,t,'warm').p50_ms)} | ${f(get('occupancy',q,t,'warm').p50_ms)} |\n`;
report+='\n| Tier | Existing groups | Alternative groups | Faces | Existing solver + snapshot bytes | Alternative solver + snapshot bytes |\n| --- | ---: | ---: | ---: | ---: | ---: |\n';
for(const q of ['FAST','FULL']){const a=get('candidate',q,0,'warm'),b=get('occupancy',q,0,'warm');report+=`| ${q} | ${a.groups} | ${b.groups} | ${a.faces} | ${a.solver_bytes+a.snapshot_bytes} | ${b.solver_bytes+b.snapshot_bytes} |\n`;}
report+='\nFour warm keys per take; descriptive worker time only. The cold solve includes the extra per-member occupancy classification queries. Warm keys retain that geometry. Near f6e58ab/e11d51c were not rerun.\n\nThe alternative retains the blocked-emitter and sealed-room controls, and open doorway bounce remains positive. See comparison.json for all-key mean/max errors and day/night timing, and the raw CSV files in this directory.\n';
fs.writeFileSync(path.join(root,'occupancy','report.md'),report);
console.log(JSON.stringify({receiver,timings:timings.filter(r=>r.scenario==='day'&&r.phase==='warm')},null,2));
