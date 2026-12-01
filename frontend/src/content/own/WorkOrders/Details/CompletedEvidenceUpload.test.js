import React from 'react';
import ReactDOM from 'react-dom';
import { act, Simulate } from 'react-dom/test-utils';
import { ThemeProvider } from '@mui/material/styles';
import { PureLightTheme } from '../../../../theme/schemes/PureLightTheme';
import { CustomSnackBarContext } from '../../../../contexts/CustomSnackBarContext';
import CompletedEvidenceUpload from './CompletedEvidenceUpload';
import { canAddCompletedEvidenceToWorkOrder } from './fieldReportUtils';

const mockDispatch = jest.fn(() => Promise.resolve());
const mockSnack = jest.fn();
jest.mock('../../../../store', () => ({ useDispatch: () => mockDispatch }));
jest.mock('../../../../slices/comment', () => ({
  addCompletedWorkOrderEvidence: (workOrderId, files) => ({ workOrderId, files })
}));
jest.mock('../../../../utils/api', () => ({ getErrorMessage: () => 'upload_error' }));
jest.mock('src/i18n/i18n', () => ({ __esModule: true, default: { dir: () => 'ltr' } }));
jest.mock('react-i18next', () => ({
  useTranslation: () => ({
    t: (key, values) => `${key}${values?.count !== undefined ? ` ${values.count}/${values.max}` : ''}`
  })
}));

let container;
const button = (text) =>
  Array.from(document.querySelectorAll('button')).find((item) =>
    item.textContent.includes(text)
  );
const lastButton = (text) =>
  Array.from(document.querySelectorAll('button'))
    .filter((item) => item.textContent.includes(text))
    .at(-1);

beforeEach(() => {
  container = document.createElement('div');
  document.body.appendChild(container);
  jest.clearAllMocks();
  URL.createObjectURL = jest.fn((file) => `blob:${file.name}`);
  URL.revokeObjectURL = jest.fn();
  act(() => {
    ReactDOM.render(
      <ThemeProvider theme={PureLightTheme}>
        <CustomSnackBarContext.Provider value={{ showSnackBar: mockSnack }}>
          <CompletedEvidenceUpload workOrderId={71} />
        </CustomSnackBarContext.Provider>
      </ThemeProvider>,
      container
    );
  });
});

afterEach(() => {
  act(() => {
    ReactDOM.unmountComponentAtNode(container);
  });
  container.remove();
});

it('allows only the exact admin role on completed work orders', () => {
  expect(canAddCompletedEvidenceToWorkOrder('COMPLETE', 'ADMIN')).toBe(true);
  expect(canAddCompletedEvidenceToWorkOrder('COMPLETE', 'LIMITED_ADMIN')).toBe(false);
  expect(canAddCompletedEvidenceToWorkOrder('COMPLETE', 'TECHNICIAN')).toBe(false);
  expect(canAddCompletedEvidenceToWorkOrder('OPEN', 'ADMIN')).toBe(false);
});

it('previews selected images and submits them in one confirmed action', async () => {
  act(() => Simulate.click(button('attach_photos')));
  const input = document.querySelector('input[type="file"]');
  const first = new File(['first'], 'first.jpg', { type: 'image/jpeg' });
  const second = new File(['second'], 'second.jpg', { type: 'image/jpeg' });
  act(() => Simulate.change(input, { target: { files: [first, second] } }));

  expect(document.querySelectorAll('img')).toHaveLength(2);
  await act(async () => Simulate.click(lastButton('attach_photos')));

  expect(mockDispatch).toHaveBeenCalledWith({
    workOrderId: 71,
    files: [first, second]
  });
  expect(mockSnack).toHaveBeenCalledWith('completed_evidence_saved', 'success');
});
