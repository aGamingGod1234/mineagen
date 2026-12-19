// The same contract goes to the tool schema and the two reference readers.
export const JAVASCRIPT_API = 'JavaScript async function body with await and return. The program result is JSON text in returnJson. Frozen facts refreshed after calls, also on bot: position {x,y,z}, player, inventory [{slot,itemId,count}], entities [{uuid,type,position,distance}], sounds, blocks, survey, currentAction, coverage. Item is an itemId or inventory row. Async functions also on bot: walkTo(pos,{sprint?,tolerance?}?), dig(block), place(support,face,item), lookAt(pos), findBlocks(id,range=24,limit=64), attack(entity), eat(item), equip(item,slot). Positions use {x,y,z}. Face is up/down/north/south/east/west. Slot is mainhand/offhand/head/chest/legs/feet. Calls return {state,reasonCode,message?}. Successful findBlocks returns an array of visible matches with distance and updates coverage. Range (0,24], limit 1..64. One pending call, 64 calls, maxActions defaults to 64, timeoutMs defaults to 30000. Danger ends the program. No Node or imports.';

// The program owns deliberate moves. The remaining calls read facts, manage
// that program or maintain the body's independent safety rules.
const JAVASCRIPT_ONLY_TOOLS = {
	runProgram: 'run_program', programStatus: 'program_status', cancelProgram: 'cancel_program', reflexes: 'reflexes',
	observe: 'observe', inspect: 'inspect', survey: 'inspect', exploreFrontier: 'explore_frontier',
	queryMemory: 'query_memory', actionStatus: 'action_status', capabilities: 'capabilities',
};
export const JAVASCRIPT_ONLY_TOOL_NAMES = Object.freeze(Object.keys(JAVASCRIPT_ONLY_TOOLS));
export const JAVASCRIPT_ONLY_TOOL_KINDS = Object.freeze(Object.values(JAVASCRIPT_ONLY_TOOLS));
