'use strict';
const $=id=>document.getElementById(id);
const key=location.hash.slice(1)||sessionStorage.getItem('chzAdminKey')||'';
if(key)sessionStorage.setItem('chzAdminKey',key);
history.replaceState(null,'',location.pathname);
let jobs=[],certs=[],chosen=new Set(),busy=false,pairUrl=null,working=false,view='waiting',refreshing=false,selectionLimit=50;
let syncGroups=[],syncSupported=false,adminExpired=false,certBusy=false,busyAction=null,activeAction=null;
let inspectedProblemCodes=[];
let exportingFullCodes=false;
let messageSource='action';
let relabels=[],relabelSignature='';
const SIGNABLE=new Set(['WAITING_SIGNATURE','BLOCKED']);
const CHECKABLE=new Set(['WAITING_SIGNATURE','BLOCKED','SUBMITTED','PROCESSING','CHECK_REQUIRED','UNKNOWN']);
const VIEW_LABELS={waiting:'Ожидают подписи',processing:'В обработке',processed:'Обработанные',problems:'Проблемы / отменённые'};
const VIEW_HINTS={waiting:'Выберите наборы одного ИНН, контура и товарной группы. Они попадут в один документ ЧЗ.',processing:'Переданные наборы можно проверять без повторной отправки.',processed:'Состав этих наборов проверен. Записи сохранены в архиве и не попадают в выбор для подписи.',problems:'Заблокированные наборы показывают конкретные КИЗ. Проверьте вложения повторно или замените физически проблемную пачку; отправленные документы не повторяются.'};
const cards=new Map();
const groupKey=j=>JSON.stringify([j.inn,j.environment,j.pg||'grocery']);
const groupLabel=j=>`ИНН ${j.inn} · ${j.environment==='production'?'PRODUCTION':'SANDBOX'} · ${j.pg||'grocery'}`;
const jobView=j=>j.status==='WAITING_SIGNATURE'?'waiting':['VERIFIED','DISAGGREGATED'].includes(j.status)?'processed':['SUBMITTING','SUBMITTED','PROCESSING','CHECK_REQUIRED'].includes(j.status)?'processing':'problems';
const isRelabelTarget=j=>relabels.some(request=>request.targetId===j.id);
const selectable=j=>CHECKABLE.has(j.status)&&(!SIGNABLE.has(j.status)||!isRelabelTarget(j));
const visibleJobs=()=>jobs.filter(j=>jobView(j)===view&&(!$('groupFilter').value||groupKey(j)===$('groupFilter').value));
const selectedJobs=()=>jobs.filter(j=>chosen.has(j.id));
const problemExportJobs=()=>chosen.size?selectedJobs():visibleJobs();
const text=(tag,value,css)=>{const n=document.createElement(tag);n.textContent=value;if(css)n.className=css;return n;};
function downloadCodes(codes,filename){
 const unique=[...new Set(codes)];
 if(!unique.length)return;
 const url=URL.createObjectURL(new Blob([unique.join('\r\n')+'\r\n'],{type:'text/plain;charset=utf-8'}));
 const link=document.createElement('a');link.href=url;link.download=filename;
 document.body.append(link);link.click();link.remove();
 setTimeout(()=>URL.revokeObjectURL(url),1000);
}
async function refreshMarkingDrafts(){
 const {drafts}=await api('/api/marking-drafts');
 $('markingDraftStatus').textContent=drafts.length?`Черновиков на ПК: ${drafts.length}`:'На ПК пока нет черновиков.';
 $('markingDrafts').replaceChildren(...drafts.map(draft=>{
  const row=text('div','','actions');
  const contour=draft.environment==='production'?'Реальный контур':'Песочница';
  row.append(text('span',`ИНН ${draft.inn} · ${contour} · ${new Date(draft.received*1000).toLocaleString('ru-RU')} · кодов: ${draft.count}`));
  const download=text('button','Скачать полные коды в TXT');
  download.onclick=markingAction(async()=>{
   const {codes}=await api('/api/marking-drafts/export',{id:draft.id});
   downloadCodes(codes,`polnye-kody-${draft.id}.txt`);
   $('markingDraftStatus').textContent=`Выгружено кодов: ${codes.length}.`;
  });
  const clear=text('button','Очистить черновик');
  clear.onclick=markingAction(async()=>{
   if(!confirm(`Удалить ${draft.count} полных кодов из черновика на ПК? Сделайте это после отправки отчёта о нанесении.`))return;
   await api('/api/marking-drafts/clear',{id:draft.id,confirmed:true});
   await refreshMarkingDrafts();
   $('markingDraftStatus').textContent='Черновик очищен. Удалите скачанный TXT после отправки отчёта.';
  });
  row.append(download,clear);
  return row;
 }));
}
function markingAction(action){
 return async event=>{
  const button=event?.currentTarget;
  if(button)button.disabled=true;
  try{await action();}
  catch(error){$('markingDraftStatus').textContent=error.message;}
  finally{if(button)button.disabled=false;}
 };
}
$('refreshMarkingDrafts').onclick=markingAction(refreshMarkingDrafts);
async function api(path,body){
 if(adminExpired)throw Error('Эта панель относится к прежнему запуску. Откройте новую панель по ссылке из окна Start_PC.cmd.');
 const controller=new AbortController();const timeout=path==='/api/certificates'?190000:body===undefined?15000:20000;
 let timer;
 const expired=new Promise((_,reject)=>{timer=setTimeout(()=>{const error=Error(body===undefined?'Помощник не ответил вовремя. Повторите обновление списка.':'Ожидание ответа истекло. Запрос не повторялся; операция могла начаться. Обновите список и проверьте её состояние.');error.connectionIssue=true;reject(error);controller.abort();},timeout);});
 try{
  return await Promise.race([(async()=>{
   const r=await fetch(path,{method:body===undefined?'GET':'POST',headers:{'X-Admin-Key':key,'Content-Type':'application/json'},body:body===undefined?undefined:JSON.stringify(body),cache:'no-store',redirect:'error',signal:controller.signal});
   if(r.status===401){adminExpired=true;working=false;busy=false;sessionStorage.removeItem('chzAdminKey');updateActions();throw Error('Помощник перезапущен: откройте новую панель по ссылке из окна Start_PC.cmd. Очередь сохранена.');}
   let data;try{data=await r.json();}catch(error){const incomplete=Error('Помощник вернул неполный или неверный ответ. Обновите список; запрос действия не повторяется.');incomplete.connectionIssue=true;throw incomplete;}
   if(!r.ok)throw Error(data.error||('HTTP '+r.status));return data;
  })(),expired]);
 }catch(error){if(path==='/api/state'&&(error.connectionIssue||['TypeError','AbortError'].includes(error.name)))error.refreshConnection=true;throw error;}
 finally{clearTimeout(timer);}
}
function message(value,error=false,source='action'){messageSource=source;$('message').textContent=value;$('message').className=error?'error':'';}
function operationText(operation){
 const o=operation;const stages={login:'Вход по УКЭП: при запросе введите PIN в окне КриптоПро',check:'Проверка статусов и составов',submit:'Подпись и отправка документа'};
 const states={RUNNING:'выполняется',QUEUED:'ожидает запуска',DONE:'завершено',ERROR:'ошибка'};
 const active=['RUNNING','QUEUED'].includes(o.state);
 const hasCounts=Number.isInteger(o.verified)&&Number.isInteger(o.pending);
 const allVerified=hasCounts&&o.total>0&&o.verified===o.total&&o.pending===0;
 const counts=hasCounts?`Состав подтверждён: ${o.verified}/${o.total} · ожидают проверки: ${o.pending}${o.rejected?' · отклонены: '+o.rejected:''}`:'';
 if(o.action==='code-check')return '';
 if(o.action==='transfer-box')return ['Замена кода коробки: '+(states[o.state]||o.state),active?stages[o.stage]:'',o.result||o.error||''].filter(Boolean).join(' · ');
 if(o.action==='process-relabel')return ['Замена с ТСД: '+(states[o.state]||o.state),active?stages[o.stage]:'',o.result||o.error||''].filter(Boolean).join(' · ');
 if(o.action==='preflight')return ['Предварительная проверка: '+(states[o.state]||o.state),o.passed!==undefined?'Готовы: '+o.passed+' · проблемные: '+o.failed:'',o.error||''].filter(Boolean).join(' · ');
 if(o.action==='submit'){
  const issue=o.verificationError||o.error||'';
  if(o.documentId){
   const lines=[`Документ принят ЧЗ: ${o.done}/${o.total} · ${o.documentId}`];
   if(counts)lines.push(counts);
   if(active)lines.push('Проверка статуса и состава выполняется.');
   else if(allVerified)lines.push('Все выбранные наборы подтверждены.');
   else if(issue)lines.push('Проверка результата не завершена. Документ повторно не отправляйте; используйте проверку статусов.');
   else lines.push('Текущий результат проверки каждого набора — в его карточке очереди.');
   if(issue)lines.push(`${allVerified?'Предыдущая ошибка проверки':'Ошибка проверки'}: ${issue}`);
   return lines.join('\n');
  }
  const header=allVerified?'Составы выбранных наборов подтверждены; UUID этой отправки не сохранён.':o.state==='ERROR'?
   (o.stage==='login'?'Отправка не начата: вход в ЧЗ не завершён.':(o.error||'').startsWith('Документ НЕ отправлен:')?'Документ НЕ отправлен — найдены проблемные наборы.':'Приём документа ЧЗ не подтверждён. Проверьте текущие статусы наборов перед дальнейшими действиями.'):
   active?`Отправка документа: ${stages[o.stage]||states[o.state]} · наборов: ${o.total}`:`Отправка: ${states[o.state]||o.state} · наборов: ${o.total}`;
  return [header,counts,issue?`${allVerified?'Предыдущая ошибка':'Ошибка'}: ${issue}`:''].filter(Boolean).join('\n');
 }
 return [`Проверка: ${states[o.state]||o.state}, ${o.done}/${o.total}${active&&o.stage?' · '+(stages[o.stage]||o.stage):''}`,counts,o.error?'Ошибка: '+o.error:''].filter(Boolean).join('\n');
}
function updateActions(){
 const selected=selectedJobs();const locked=working||busy||adminExpired;
 const canSign=selected.length>0&&selected.every(j=>SIGNABLE.has(j.status)&&!j.documentId);
 const canCheck=selected.length>0&&selected.every(j=>CHECKABLE.has(j.status));
 const common=adminExpired?'Откройте новую панель из окна Start_PC.cmd: ключ прежней панели устарел.':working?'Выполняется операция; её этап и прогресс показаны ниже.':busy?'Запрос выполняется; дождитесь ответа помощника.':'';
 const certificate=certBusy?'Идёт поиск сертификатов на ПК.':!$('certificates').value?'Найдите и выберите сертификат УКЭП.':'';
 const scoped=jobs.filter(j=>!$('groupFilter').value||groupKey(j)===$('groupFilter').value);
 const unsent=scoped.some(j=>SIGNABLE.has(j.status)&&!j.documentId);
 const signReason=common||(!selected.length?(unsent?'Выберите наборы на вкладке «Ожидают подписи».':'Нет наборов для подписи: отправленные и обработанные повторно не подписываются.'):!canSign?'Подписать можно только наборы, ещё не отправленные в ЧЗ.':certificate);
 const preflightReason=common||(!canSign?'Выберите неотправленные наборы.':certificate);
 $('preflight').disabled=!!preflightReason;$('preflight').title=preflightReason;
 $('inspectButton').disabled=!!common||!!certificate;
 const checkReason=common||(!selected.length?(scoped.some(j=>CHECKABLE.has(j.status))?'Выберите неподтверждённые наборы для проверки.':'Нет неподтверждённых наборов для проверки.'):!canCheck?'Обработанные и отменённые наборы не требуют проверки.':certificate);
 const cancelReason=common||(!selected.length?(unsent?'Выберите наборы, ещё не отправленные в ЧЗ.':'Нет наборов до отправки, доступных для отмены.'):!canSign?'Отменить можно только наборы до отправки в ЧЗ.':'');
 for(const [id,reason] of [['sign',signReason],['check',checkReason],['cancelUnsent',cancelReason]]){$(id).disabled=!!reason;$(id).title=reason;}
 $('actionReasons').textContent=`Подписать: ${signReason||'доступно'}\nПроверить: ${checkReason||'доступно'}\nОтменить: ${cancelReason||'доступно'}`;
 const syncGroup=selectedSyncGroup();
 const syncReason=common||(!syncSupported?'Обновите помощник до версии 1.3.4.':!syncGroup?'Выберите организацию и контур над очередью.':!syncGroup.pending?(syncGroup.allVerified?'Все наборы этой организации подтверждены.':'Нет наборов, ожидающих проверки. Смотрите разделы обработанных и проблем.'):certificate);
 $('loginCheck').disabled=!!syncReason;$('loginCheck').title=syncReason;$('syncActionReason').textContent=syncReason||`Проверить все неподтверждённые: ${syncGroup.pending}. Новые документы не отправляются.`;
 $('refreshView').disabled=adminExpired||refreshing;
 $('loadCertificates').disabled=adminExpired||certBusy;
 for(const id of ['sign','check','cancelUnsent','loginCheck','preflight','inspectButton'])$(id).setAttribute('aria-busy',String(!adminExpired&&((busy&&busyAction===id)||(working&&activeAction===id))));
 $('loadCertificates').setAttribute('aria-busy',String(certBusy&&!adminExpired));
 $('refreshView').setAttribute('aria-busy',String(refreshing&&!adminExpired));
 $('adminExpired').hidden=!adminExpired;
 $('selectAll').disabled=locked||!visibleJobs().some(j=>selectable(j));
 $('selectAll').textContent=`Выбрать все подходящие (до ${selectionLimit})`;
 $('clearSelection').disabled=locked||!selected.length;
 const exportButton=$('exportProblemKiz');
 exportButton.hidden=view!=='problems';
 exportButton.disabled=adminExpired||view!=='problems'||!problemExportJobs().some(job=>job.problemCodes?.length);
 exportButton.title=chosen.size?'Из выбранных наборов':'Из всех наборов в списке';
 const exportJobs=problemExportJobs();
 const fullProblemButton=$('exportFullProblemKiz');
 fullProblemButton.hidden=view!=='problems';
 fullProblemButton.disabled=adminExpired||exportingFullCodes||view!=='problems'||!exportJobs.some(job=>job.problemCodes?.length);
 $('exportFullSetCodes').disabled=adminExpired||exportingFullCodes||!exportJobs.some(job=>job.fullCodeCount);
 $('exportFullSetCodes').title=fullProblemButton.title=exportButton.title;
 $('exportInspectedKiz').disabled=adminExpired||!inspectedProblemCodes.length;
 $('selectionSummary').textContent=selected.length?`Выбрано: ${selected.length}${canSign?' · 1 документ ЧЗ':''}`:'Наборы не выбраны';
 $('selectionDocument').hidden=!canSign;
 if(canSign)$('selectedDocument').textContent=JSON.stringify({participantId:selected[0].inn,aggregationUnits:selected.map(j=>({unitSerialNumber:j.setCode,sntins:j.children}))},null,2);
 for(const [id,c] of cards){const j=jobs.find(j=>j.id===id);c.cb.checked=chosen.has(id);c.cb.disabled=locked||!j||!selectable(j);}
}
function selectedSyncGroup(){
 const explicit=$('groupFilter').value||(selectedJobs()[0]?groupKey(selectedJobs()[0]):'');
 if(explicit)return syncGroups.find(group=>groupKey(group)===explicit)||null;
 const pending=syncGroups.filter(group=>group.pending>0);return pending.length===1?pending[0]:syncGroups.length===1?syncGroups[0]:null;
}
function drawSync(){
 const relevant=syncGroups.filter(group=>!$('groupFilter').value||groupKey(group)===$('groupFilter').value);
 const label=stamp=>stamp?new Date(stamp*1000).toLocaleString('ru-RU'):'ещё не было';
 $('syncStatus').textContent=relevant.map(group=>{
  let state=!group.pending?(group.allVerified?'Все наборы подтверждены.':'Нет наборов, ожидающих проверки. Смотрите разделы обработанных и проблем.'):group.requiresLogin?(group.session==='expired'?'Вход в ЧЗ истёк.':'После запуска помощника вход в ЧЗ ещё не выполнен.')+' Нажмите «Войти в ЧЗ и проверить все неподтверждённые».':group.error?'Проверка не завершена; вход сохранён. Автопроверка повторится.':'Вход активен; автопроверка выполняется каждые 20 секунд.';
  return `${groupLabel(group)} · ожидают проверки: ${group.pending}${group.verified!==undefined?' · подтверждены: '+group.verified:''}${group.failed?' · отклонены: '+group.failed:''}${group.cancelled?' · отменены: '+group.cancelled:''}\n${state}\nПоследняя попытка: ${label(group.lastAttempt)} · завершённая проверка: ${label(group.lastSuccess)}${group.error?'\nОшибка: '+group.error:''}`;
 }).join('\n\n')||'Наборов для проверки пока нет.';
}
function pruneSelection(){
 const eligible=new Set(visibleJobs().filter(selectable).map(j=>j.id));
 chosen=new Set([...chosen].filter(id=>eligible.has(id)).slice(0,selectionLimit));
}
function changeSelection(j,checked){
 if(working||busy||!selectable(j)){draw();return;}
 if(checked){
  const first=selectedJobs()[0];
  if(first&&groupKey(first)!==groupKey(j)){message('Выберите одну организацию, один контур и одну товарную группу. Сначала снимите текущий выбор.',true);draw();return;}
  if(chosen.size>=selectionLimit){message(`За одну операцию можно выбрать до ${selectionLimit} наборов. Остальные можно обработать следующей партией.`,true);draw();return;}
  chosen.add(j.id);
 }else chosen.delete(j.id);
 updateActions();
}
function updateGroups(){
 const groups=new Map(jobs.map(j=>[groupKey(j),groupLabel(j)]));
 const values=[['','Все организации'],...groups.entries()];
 const signature=JSON.stringify(values);
 if($('groupFilter').dataset.signature===signature)return;
 const previous=$('groupFilter').value;
 $('groupFilter').replaceChildren(...values.map(([value,label])=>{const option=text('option',label);option.value=value;return option;}));
 $('groupFilter').value=groups.has(previous)?previous:'';
 $('groupFilter').dataset.signature=signature;
}
function updateCard(j){
 let c=cards.get(j.id);
 if(!c){
  const card=text('article','','job');const label=document.createElement('label');
  const cb=document.createElement('input');cb.type='checkbox';
  const title=text('span','','title mono');label.append(cb,title);card.append(label);
  const meta=text('p','','meta'),status=text('p','','status'),detail=text('p',''),documentLine=text('p','','mono');
  card.append(meta,status,detail,documentLine);
  const details=document.createElement('details');details.append(text('summary','Проверить состав набора'));
  const expected=text('pre',''),product=text('pre','');details.append(expected,product);card.append(details);
  const replaceBox=document.createElement('details');replaceBox.append(text('summary','Заменить проблемную пачку (только до отправки)'));
  const oldInput=document.createElement('select'),newInput=document.createElement('input');newInput.placeholder='Новый КИЗ с физической пачки';
  const replaceButton=text('button','Заменить локально');replaceButton.type='button';replaceBox.append(oldInput,newInput,replaceButton);card.append(replaceBox);
  replaceButton.onclick=run(async()=>{
   if(working||busy)throw Error('Дождитесь завершения операции');
   const current=jobs.find(x=>x.id===j.id);if(!current||current.status!=='BLOCKED'||current.documentId)throw Error('Набор уже не доступен для замены');
   if(!newInput.value.trim())throw Error('Отсканируйте новый КИЗ');
   if(!confirm('Вы физически заменили пачку в наборе '+current.setCode+'? Старое задание будет отменено, новое сохранено. Документ в ЧЗ не отправляется.'))return;
   busy=true;updateActions();try{await api('/api/replace-child',{confirmed:true,id:current.id,hash:current.payloadHash,old:oldInput.value,new:newInput.value});await refresh();message('Замена сохранена. Проверьте новое задание на вкладке «Ожидают подписи»; обновите ТСД.');}finally{busy=false;updateActions();}
  });
  const relabel=document.createElement('details');relabel.append(text('summary','Заменить код коробки'));
  const newBox=document.createElement('input');newBox.placeholder='Считайте новую этикетку коробки';
  newBox.setAttribute('aria-label','Новый код коробки');
  const relabelHint=text('p','');
  const relabelButton=text('button','Подтвердить замену');relabelButton.type='button';
  relabel.append(newBox,relabelHint,relabelButton);card.append(relabel);
  relabelButton.onclick=run(async()=>{
   if(working||busy)throw Error('Дождитесь завершения операции');
   const current=jobs.find(x=>x.id===j.id);
   if(!current)throw Error('Набор больше не доступен для замены.');
   if(current.status==='VERIFIED'){
    const thumb=$('certificates').value;
    if(!thumb)throw Error('Выберите сертификат УКЭП.');
    if(!current.boxTransfer){
     if(!newBox.value.trim())throw Error('Считайте новый Data Matrix коробки.');
     if(!confirm(`Расформировать ${current.setCode} в Честном Знаке?\nИНН ${current.inn} · ${current.environment}\nНовая этикетка останется привязана к этому составу. После подтверждения ЧЗ заново подпишите формирование набора.`))return;
    }else if(newBox.value.trim()&&newBox.value!==current.boxTransfer.newCode){
     if(!confirm('Использовать эту новую этикетку после подтверждения расформирования?'))return;
    }
    busy=true;updateActions();
    try{await api('/api/transfer-box',{confirmed:true,id:current.id,hash:current.payloadHash,new:newBox.value||null,thumbprint:thumb});working=true;message('Операция запущена. При запросе введите PIN в окне КриптоПро.');await refresh();}finally{busy=false;updateActions();}
    return;
   }
   if(!SIGNABLE.has(current.status)||current.documentId)throw Error('Набор больше не доступен для замены до отправки.');
   if(!newBox.value.trim())throw Error('Считайте новый Data Matrix коробки.');
   if(!confirm('Новая этикетка нанесена на эту коробку, а прежний код закрыт? Пачки останутся в составе исправленного набора.'))return;
   busy=true;updateActions();try{await api('/api/replace-box',{confirmed:true,id:current.id,hash:current.payloadHash,new:newBox.value});await refresh();message('Код коробки заменён. Исправленный набор находится во вкладке «Ожидают подписи».');}finally{busy=false;updateActions();}
  });
  c={card,cb,title,meta,status,detail,documentLine,expected,product,details,replaceBox,oldInput,replaceButton,relabel,newBox,relabelHint,relabelButton,payloadHash:null,transferCode:null};cards.set(j.id,c);
  cb.onchange=()=>{const current=jobs.find(x=>x.id===j.id);if(current)changeSelection(current,cb.checked);};
 }
 c.cb.hidden=!selectable(j);c.cb.setAttribute('aria-label','Выбрать набор '+j.setCode);
 c.title.textContent=j.setCode;
 c.meta.textContent=`${j.environment==='production'?'PRODUCTION — РЕАЛЬНЫЙ ЧЗ':'SANDBOX — ТЕСТОВЫЙ КОНТУР'} · ИНН ${j.inn} · ${j.children.length} пачек · ${j.pg||'grocery'}`;
 if(Number.isInteger(j.fullCodeCount))c.meta.textContent+=` · полные коды ${j.fullCodeCount}/${j.children.length+1}`;
 c.status.textContent=j.statusRu;c.status.className='status'+(j.status==='VERIFIED'?' success':['UNKNOWN','REJECTED','BLOCKED'].includes(j.status)?' error':'');
 c.detail.textContent=j.detail||'';c.detail.className=j.status==='BLOCKED'?'error mono issue-detail':'issue-detail';c.replaceBox.hidden=j.status!=='BLOCKED'||!!j.documentId||isRelabelTarget(j);
 c.relabel.hidden=relabels.some(request=>request.jobId===j.id)||(j.status!=='VERIFIED'&&(!SIGNABLE.has(j.status)||!!j.documentId||isRelabelTarget(j)));
 if(j.boxTransfer&&c.transferCode!==j.boxTransfer.newCode){c.transferCode=j.boxTransfer.newCode;c.newBox.value=c.transferCode;}
 c.relabelButton.textContent=j.boxTransfer?'Проверить расформирование':j.status==='VERIFIED'?'Подписать расформирование':'Подтвердить замену';
 c.relabelHint.textContent=j.boxTransfer?(j.boxTransfer.documentId?`Документ расформирования ${j.boxTransfer.documentId}`:'Ожидается подтверждение результата в ЧЗ.'):
  j.status==='VERIFIED'?'Выберите УКЭП. После расформирования помощник проверит состав и подготовит новый набор к подписи.':'';
 const count=j.documentId?jobs.filter(x=>x.documentId===j.documentId&&groupKey(x)===groupKey(j)).length:0;
 c.documentLine.hidden=!j.documentId;c.documentLine.textContent=j.documentId?`Документ ЧЗ: ${j.documentId}${count>1?` · общий для ${count} наборов`:''}`:'';
 if(c.payloadHash!==j.payloadHash){
  c.oldInput.replaceChildren(...j.children.map(code=>{const o=text('option',code);o.value=code;return o;}));
  c.expected.textContent=Object.entries(j.template.expected).map(([g,n])=>`${g} × ${n}`).join('\n');
  c.product.textContent=JSON.stringify({participantId:j.inn,aggregationUnits:[{unitSerialNumber:j.setCode,sntins:j.children}]},null,2);
  c.payloadHash=j.payloadHash;
 }
 return c.card;
}
function relabelStatus(request){
 if(request.targetState==='VERIFIED')return 'Новый набор сформирован. Состав подтверждён.';
 if(request.formationId)return request.targetState==='REJECTED'?'ЧЗ отклонил формирование.':'Документ формирования принят. Ожидается подтверждение состава.';
 if(request.targetState==='UNKNOWN')return 'Результат отправки неизвестен. Помощник проверяет статус нового кода.';
 if(request.targetId)return request.running?'Подписывается формирование нового набора.':'Пачки освобождены. Ожидается продолжение формирования.';
 if(request.disaggregationId)return request.running?'Ожидается освобождение пачек в ЧЗ.':'Документ расформирования принят. Продолжите заявку для проверки.';
 if(request.started)return 'Приём расформирования не подтверждён. Проверяется фактический статус старого кода.';
 return request.running?'Помощник проверяет старый состав и новую этикетку.':'Заявка с ТСД ожидает подтверждения.';
}
function drawRelabels(){
 const section=$('relabelSection'), list=$('relabelRequests');section.hidden=!relabels.length;
 const signature=JSON.stringify(relabels);
 if(signature===relabelSignature)return;
 relabelSignature=signature;
 list.replaceChildren(...relabels.map(request=>{
  const card=text('article','','job');
  card.append(text('p',groupLabel(request),'meta'),text('p',`${request.oldCode} → ${request.newCode}`,'title mono'),text('p',relabelStatus(request),'status'));
  if(request.disaggregationId)card.append(text('p',`Расформирование · ${request.disaggregationId}`,'mono'));
  if(request.formationId)card.append(text('p',`Формирование · ${request.formationId}`,'mono'));
  if(request.issue || request.targetState==='REJECTED')card.append(text('p',request.issue||request.targetDetail,'error issue-detail'));
  if(!request.running&&!request.formationId&&request.targetState!=='VERIFIED'&&request.targetState!=='UNKNOWN'){
   const proceed=text('button',request.started?'Продолжить замену':'Подтвердить оба документа','primary');
   proceed.onclick=run(async()=>{
    if(working||busy)throw Error('Дождитесь завершения операции');
    const thumb=$('certificates').value;if(!thumb)throw Error('Выберите сертификат УКЭП.');
    const certificate=certs.find(item=>item.thumbprint===thumb);
    if(!confirm(`Подтвердить расформирование старого набора и формирование нового?\n${groupLabel(request)}\n${request.oldCode} → ${request.newCode}\nСертификат: ${certificate?.subject||thumb}\n\nФормирование начнётся после подтверждения освобождения каждой пачки в ЧЗ.`))return;
    busy=true;updateActions();
    try{await api('/api/process-relabel',{id:request.jobId,thumbprint:thumb,confirmed:true});working=true;message('Замена запущена. При запросе введите PIN КриптоПро.');await refresh();}finally{busy=false;updateActions();}
   });
   card.append(proceed);
  }
  if(!request.running&&!request.started){
   const cancel=text('button','Отменить заявку');
   cancel.onclick=run(async()=>{
    if(working||busy)throw Error('Дождитесь завершения операции');
    if(!confirm('Отменить заявку с ТСД и освободить новую этикетку для другой заявки?'))return;
    busy=true;updateActions();try{await api('/api/cancel-relabel',{id:request.jobId,confirmed:true});await refresh();}finally{busy=false;updateActions();}
   });
   card.append(cancel);
  }
  return card;
 }));
}
function draw(){
 updateGroups();pruneSelection();
 drawRelabels();
 drawSync();
 for(const [name,label] of Object.entries(VIEW_LABELS)){
  const tab=$('tab-'+name);tab.textContent=`${label} (${jobs.filter(j=>jobView(j)===name).length})`;tab.setAttribute('aria-pressed',String(view===name));
 }
 $('queueHint').textContent=VIEW_HINTS[view];
 const existing=new Set(jobs.map(j=>j.id));for(const id of cards.keys())if(!existing.has(id))cards.delete(id);
 const root=$('jobs');const nodes=visibleJobs().map(updateCard);const wanted=new Set(nodes);
 for(const child of [...root.children])if(!wanted.has(child))root.removeChild(child);
 nodes.forEach((node,i)=>{if(root.children[i]!==node)root.insertBefore(node,root.children[i]||null);});
 if(!nodes.length)root.append(text('p',!jobs.length?'Очередь пуста. Соберите набор на ТСД и нажмите «Передать на ПК».':'В этом разделе и выбранной организации наборов нет.','empty-queue'));
 updateActions();
}
async function refresh(){
 if(refreshing||adminExpired)return;
 refreshing=true;updateActions();
 try{
  const data=await api('/api/state');jobs=data.jobs;relabels=data.relabels||[];
  syncSupported=Array.isArray(data.syncGroups);syncGroups=data.syncGroups||[];
  selectionLimit=Number.isInteger(data.selectionLimit)&&data.selectionLimit>0&&data.selectionLimit<=500?data.selectionLimit:50;
  $('version').textContent='Версия '+data.version+' · опытная сборка';$('dataDir').textContent=data.dataDir;
  $('operations').textContent=Object.values(data.operations).map(operationText).filter(Boolean).join('\n\n');
  const active=Object.values(data.operations).find(o=>['RUNNING','QUEUED'].includes(o.state));
  drawInspect(data.operations);
  working=!!active;activeAction=active?(active.action==='submit'?'sign':active.action==='login-check'?'loginCheck':active.action==='preflight'?'preflight':active.action==='code-check'?'inspectButton':'check'):null;draw();
  if(messageSource==='refresh')message('',false,'none');
 }catch(error){working=false;activeAction=null;throw error;}finally{refreshing=false;updateActions();}
}
async function perform(action){
 if(working||busy)throw Error('Дождитесь завершения текущей операции');
 const selected=selectedJobs();const thumb=$('certificates').value;
 if(!selected.length)throw Error('Выберите хотя бы один набор');if(!thumb)throw Error('Выберите сертификат УКЭП');
 if(new Set(selected.map(groupKey)).size!==1)throw Error('Выберите одну организацию, один контур и одну товарную группу');
 if(['submit','preflight'].includes(action)&&selected.some(j=>!SIGNABLE.has(j.status)||j.documentId))throw Error('Есть уже отправленные наборы. Для них используйте «Проверить», а не повторную отправку.');
 if(action==='refresh'&&selected.some(j=>!CHECKABLE.has(j.status)))throw Error('Для проверки выберите переданные наборы с неподтверждённым результатом.');
 const c=certs.find(c=>c.thumbprint===thumb);
 const msg=`${action==='submit'?'ПОДПИСАТЬ И ОТПРАВИТЬ в ЧЗ':'Проверить в ЧЗ (без повторной отправки)'}\nНаборов: ${selected.length}${action==='submit'?' · один общий документ':''}\nИНН: ${selected[0].inn}\nКонтур: ${selected[0].environment}\nТоварная группа: ${selected[0].pg||'grocery'}\nСертификат: ${c?.subject||thumb}\n\n${action==='submit'?'Это не черновик. Вы проверили состав и действительно подтверждаете отправку?':'Будет выполнен вход по УКЭП и чтение сведений. Продолжить?'}`;
 if(!confirm(msg))return;
 busy=true;busyAction=action==='submit'?'sign':action==='preflight'?'preflight':'check';updateActions();
 try{await api('/api/'+action,{confirmed:true,thumbprint:thumb,items:selected.map(j=>({id:j.id,hash:j.payloadHash}))});working=true;activeAction=busyAction;message('Операция запущена. При запросе введите PIN в окне КриптоПро.');await refresh();}finally{busy=false;busyAction=null;updateActions();}
}
async function showQr(){
 if(pairUrl)URL.revokeObjectURL(pairUrl);
 const host=$('hostSelect').value;
 const r=await fetch('/api/pair.svg?host='+encodeURIComponent(host),{headers:{'X-Admin-Key':key},cache:'no-store'});
 if(!r.ok)throw Error((await r.json()).error);pairUrl=URL.createObjectURL(await r.blob());$('pairImage').src=pairUrl;
}
function run(fn){return async()=>{try{await fn();}catch(e){message(String(e.message||e),true,e.refreshConnection?'refresh':'action');}};}
$('showPair').onclick=run(async()=>{
 const c=await api('/api/connection');$('pairBox').hidden=false;$('hostSelect').replaceChildren();
 for(const h of c.addresses){const option=text('option',h);option.value=h;$('hostSelect').append(option);}
 $('manualPair').textContent=`Адрес: ${c.url||'Не определён'}\nКлюч ПК: ${c.deviceKey}\nSHA-256 сертификата ПК: ${c.certificateSha256}`;
 $('connectionText').textContent=c.url||'ПК не получил локальный адрес. Проверьте подключение к роутеру.';await showQr();
});
$('hostSelect').onchange=run(async()=>{const c=await api('/api/connection');const url=`https://${$('hostSelect').value}:${c.lanPort}`;$('connectionText').textContent=url;$('manualPair').textContent=`Адрес: ${url}\nКлюч ПК: ${c.deviceKey}\nSHA-256 сертификата ПК: ${c.certificateSha256}`;await showQr();});
$('loadCertificates').onclick=run(async()=>{
 certBusy=true;updateActions();message('Чтение сертификатов с ПК...');
 try{
  certs=(await api('/api/certificates',{})).certificates;
  $('certificates').replaceChildren(text('option','Выберите сертификат'));$('certificates').options[0].value='';
  for(const c of certs){const o=text('option',c.subject+' · до '+c.validTo);o.value=c.thumbprint;$('certificates').append(o);}
  message(certs.length?'Сертификаты найдены. Проверьте организацию.':'Не найдено действующих сертификатов с закрытым ключом.');
 }finally{certBusy=false;updateActions();}
});
$('certificates').onchange=()=>{const c=certs.find(c=>c.thumbprint===$('certificates').value);$('certDetail').textContent=c?'Отпечаток: '+c.thumbprint:'';updateActions();};
$('preflight').onclick=run(()=>perform('preflight'));$('sign').onclick=run(()=>perform('submit'));$('check').onclick=run(()=>perform('refresh'));
$('refreshView').onclick=run(refresh);
$('backup').onclick=run(async()=>message('Копия сохранена: '+(await api('/api/backup',{})).path));
$('exportProblemKiz').onclick=()=>{
 if(!$('exportProblemKiz').disabled)downloadCodes(problemExportJobs().flatMap(job=>job.problemCodes||[]),'problemnye-kiz-ochered.txt');
};
async function exportFullSetCodes(problemsOnly){
 const button=$(problemsOnly?'exportFullProblemKiz':'exportFullSetCodes');
 if(button.disabled)return;
 const ids=problemExportJobs().map(job=>job.id);
 exportingFullCodes=true;updateActions();
 try{
  const path=problemsOnly?'export-full-problems':'export-full-codes';
  const {codes,missing}=await api('/api/jobs/'+path,{ids});
  downloadCodes(codes,problemsOnly?'problemnye-polnye-kiz.txt':'polnye-kody-naborov.txt');
  message(`Выгружено полных кодов: ${codes.length}.${missing?` Без сохранённого криптохвоста: ${missing}. Для них нужна этикетка или исходный файл.`:''}`,!codes.length);
 }finally{exportingFullCodes=false;updateActions();}
}
$('exportFullSetCodes').onclick=run(()=>exportFullSetCodes(false));
$('exportFullProblemKiz').onclick=run(()=>exportFullSetCodes(true));
$('exportInspectedKiz').onclick=()=>{
 if(!$('exportInspectedKiz').disabled)downloadCodes(inspectedProblemCodes,'problemnye-kiz-proverka.txt');
};
for(const name of Object.keys(VIEW_LABELS))$('tab-'+name).onclick=()=>{view=name;chosen.clear();draw();message('Раздел изменён; выбор снят. Отметьте наборы в этом разделе.');};
$('groupFilter').onchange=()=>{chosen.clear();draw();message('Организация или контур изменены; выбор наборов снят.');};
$('clearSelection').onclick=()=>{chosen.clear();updateActions();};
$('selectAll').onclick=run(async()=>{
 const candidates=visibleJobs().filter(selectable);if(!candidates.length)return;
 const group=$('groupFilter').value||(selectedJobs()[0]?groupKey(selectedJobs()[0]):'');
 const groups=new Set(candidates.map(groupKey));
 if(!group&&groups.size>1)throw Error('Выберите организацию и контур в списке над очередью, затем нажмите «Выбрать все подходящие».');
 const matching=candidates.filter(j=>!group||groupKey(j)===group);
 chosen=new Set(matching.slice(0,selectionLimit).map(j=>j.id));updateActions();
 message(matching.length>selectionLimit?`Всего подходящих: ${matching.length}. Лимит одной операции: ${selectionLimit}. Выбраны первые ${selectionLimit}; ещё ${matching.length-selectionLimit} останутся для следующей партии.`:`Выбрано ${chosen.size} ${view==='waiting'?'наборов для одного документа ЧЗ':'наборов для проверки результата'}.`);
});
run(refresh)();setInterval(run(refresh),2000);

$('loginCheck').onclick=run(async()=>{
 if(working||busy)throw Error('Дождитесь завершения текущей операции');
 const group=selectedSyncGroup();const thumb=$('certificates').value;
 if(!group||!group.pending)throw Error('Выберите организацию с неподтверждёнными наборами');
 if(!thumb)throw Error('Выберите сертификат УКЭП');
 const certificate=certs.find(c=>c.thumbprint===thumb);
 if(!confirm(`Войти в ЧЗ по УКЭП и проверить все неподтверждённые наборы\n${groupLabel(group)}\nНаборов: ${group.pending}\nСертификат: ${certificate?.subject||thumb}\n\nПодпись используется для входа. Новые документы не отправляются. При запросе введите PIN в окне КриптоПро. Продолжить?`))return;
 busy=true;busyAction='loginCheck';updateActions();
 try{await api('/api/login-check',{confirmed:true,thumbprint:thumb,group:{inn:group.inn,environment:group.environment,pg:group.pg||'grocery'}});working=true;activeAction='loginCheck';message('Вход и проверка запущены. После входа автопроверка возобновится; документы повторно не отправляются.');await refresh();}
 finally{busy=false;busyAction=null;updateActions();}
});

$('cancelUnsent').onclick=run(async()=>{
 if(working||busy)throw Error('Дождитесь завершения текущей операции');
 const selected=selectedJobs();
 if(!selected.length||selected.some(j=>!SIGNABLE.has(j.status)||j.documentId))throw Error('Отменить можно только выбранные наборы, ещё не отправленные в ЧЗ');
 if(!confirm(`Отменить ${selected.length} неотправленных наборов? Затем обновите статусы на ТСД: коды можно будет собрать заново с правильным шаблоном.`))return;
 busy=true;busyAction='cancelUnsent';updateActions();
 try{await api('/api/cancel',{confirmed:true,items:selected.map(j=>({id:j.id,hash:j.payloadHash}))});chosen.clear();await refresh();message('Неотправленные наборы отменены. Обновите статусы на ТСД перед повторной сборкой.');}finally{busy=false;busyAction=null;updateActions();}
});

if ($('catalogForm')) {
 let cursor=null, codes=[], matches=new Set(), count=0, loading=false;
 async function findCatalog(reset) {
  if(loading)return;
  loading=true;
  const output=$('catalogResults'), status=$('catalogStatus'), more=$('catalogNext');
  if(reset){output.replaceChildren();cursor=null;matches=new Set();count=0;}
  more.hidden=true;status.textContent='Ищу в общей базе…';
  try {
   const page=await api('/api/catalog/read',{codes,cursor});
   for(const item of page.items){
    count++;
    for(const code of item.matchedCodes)matches.add(code);
    const card=text('details','');
    card.append(text('summary',`${item.setCode} · ${item.statusRu}`),
      text('p',`ИНН ${item.inn} · ${item.environment} · ${item.sources.join(', ')}${item.documentId?' · документ '+item.documentId:''}`),
      text('pre',item.children.join('\n'),'mono'));
    output.append(card);
   }
   cursor=page.cursor;more.hidden=!cursor;
   const absent=page.searched.filter(code=>!matches.has(code));
   status.textContent=`Наборов показано: ${count}${!cursor&&absent.length?' · Не найдено кодов: '+absent.length:''}`;
   if(!cursor&&absent.length) output.append(text('pre',absent.join('\n'),'mono'));
  } catch(error) { status.textContent=error.message;more.hidden=!cursor; }
  finally { loading=false; }
 }
 $('catalogForm').onsubmit=event=>{event.preventDefault();if(loading)return;codes=$('catalogCodes').value.split(/\r?\n/).filter(code=>code.trim());findCatalog(true);};
 $('catalogAll').onclick=()=>{if(loading)return;$('catalogCodes').value='';codes=[];findCatalog(true);};
 $('catalogNext').onclick=()=>findCatalog(false);
}

let inspectShown='';
function drawInspect(operations){
 const entry=Object.entries(operations).filter(([,o])=>o.action==='code-check').at(-1);
 if(!entry){
  if(inspectShown){$('inspectResults').replaceChildren();$('inspectStatus').textContent='';}
  inspectShown='';inspectedProblemCodes=[];return;
 }
 const [id,o]=entry,signature=id+':'+o.state+':'+o.done;
 if(signature===inspectShown)return;
 inspectShown=signature;$('inspectStatus').textContent=o.error||('Проверка КИЗ: '+o.state+' '+o.done+'/'+o.total);
 inspectedProblemCodes=o.state==='DONE'?(o.results||[]).filter(result=>result.problemKiz).map(result=>result.code):[];
 const root=$('inspectResults');root.replaceChildren();
 for(const result of o.results||[]){
  const card=text('article','','job');card.append(text('h3',result.code,'mono'),text('p',result.error||('Фактический статус: '+result.statusRu+' ('+(result.status||'нет поля')+')'),result.error?'error':'status'),
   text('p','Владелец (ИНН): '+(result.owner||'не возвращён')+' · Особое состояние: '+(result.statusEx||'нет сведений')+' · Родитель: '+(result.parent||'не указан'),'mono'));
  for(const match of result.matches)card.append(text('p','Набор в очереди: '+match.setCode+' · '+match.status,'mono'));
  const raw=document.createElement('details');raw.append(text('summary','Ответ ЧЗ'),text('pre',result.raw));card.append(raw);root.append(card);
 }
}
$('inspectButton').onclick=run(async()=>{
 if(working||busy)throw Error('Дождитесь завершения операции');
 const selected=selectedSyncGroup(),inn=$('inspectInn').value.trim()||selected?.inn,environment=$('inspectEnv').value||selected?.environment;
 const codes=$('inspectCodes').value.split(/\r?\n/).filter(x=>x.trim());const thumb=$('certificates').value;
 if(!inn||!environment||!thumb||!codes.length||codes.length>50)throw Error('Укажите ИНН, контур, сертификат и 1–50 кодов');
 if(!confirm('Запросить сведения о '+codes.length+' КИЗ через ЧЗ, ИНН '+inn+' ('+environment+')? Документы не отправляются.'))return;
 busy=true;busyAction='inspectButton';updateActions();
 try{await api('/api/code-check',{confirmed:true,thumbprint:thumb,group:{inn,environment,pg:'grocery'},codes});$('inspectStatus').textContent='Проверка запущена';await refresh();}
 finally{busy=false;busyAction=null;updateActions();}
});
