// 대기열을 거쳐 예매하는 시나리오(ADR-0010). 실행 방법: ../README.md
import { createRuntime } from './common.js';

const scenario = createRuntime('queue', null, null);
export const options = scenario.options;
export const setup = scenario.setup;
export const handleSummary = scenario.handleSummary;
export default scenario.run;
