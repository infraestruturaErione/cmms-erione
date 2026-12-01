import Comment from '../../../../models/owns/comment';
import File from '../../../../models/owns/file';
import WorkOrder from '../../../../models/owns/workOrder';

export const FIELD_REPORT_PREFIX = '[Relato em campo]';
export const FIELD_EVIDENCE_AUTO_TEXT = 'Photo evidence registered.';

const PHOTO_ONLY_FIELD_REPORT_TEXTS = [
  FIELD_EVIDENCE_AUTO_TEXT,
  'Evid\u00eancia fotogr\u00e1fica registrada.',
  'Evidencia fotografica registrada.'
];

const normalizeFieldText = (value: string) =>
  value
    .normalize('NFD')
    .replace(/[\u0300-\u036f]/g, '')
    .trim()
    .toLowerCase();

export const isFieldReportComment = (comment: Comment): boolean =>
  !!comment.content?.startsWith(FIELD_REPORT_PREFIX);

export const getFieldReportText = (content?: string): string => {
  if (!content?.startsWith(FIELD_REPORT_PREFIX)) return '';

  const text = content.slice(FIELD_REPORT_PREFIX.length).trim();
  const normalizedText = normalizeFieldText(text);
  const isPhotoOnlyText = PHOTO_ONLY_FIELD_REPORT_TEXTS.some(
    (photoText) => normalizeFieldText(photoText) === normalizedText
  );

  return isPhotoOnlyText ? '' : text;
};

export const isFieldEvidenceImage = (file: File): boolean =>
  file.type === 'IMAGE' ||
  (file.url
    ? /\.(jpe?g|png|gif|webp|bmp|svg)(\?|$)/i.test(file.url)
    : /\.(jpe?g|png|gif|webp|bmp|svg)$/i.test(file.name ?? ''));

export interface FieldEvidenceItem {
  id: string;
  file: File;
  source: 'fieldComment' | 'workOrder';
  author?: string;
  date?: string;
}

const getEvidenceFileKey = (file: File): string => {
  const path = (file as File & { path?: string }).path;
  if (file.id !== undefined && file.id !== null) return `id-${file.id}`;
  if (file.url) return `url-${file.url}`;
  if (path) return `path-${path}`;
  return `name-${file.name}`;
};

// Share the display list with its counter; do not create synthetic field reports.
export const getFieldEvidenceItems = (
  comments: Comment[],
  workOrder?: Pick<WorkOrder, 'image' | 'files'>
): FieldEvidenceItem[] => {
  const seen = new Set<string>();
  const items: FieldEvidenceItem[] = [];
  const add = (
    file: File,
    metadata: Omit<FieldEvidenceItem, 'id' | 'file'>
  ) => {
    const key = getEvidenceFileKey(file);
    if (seen.has(key)) return;
    seen.add(key);
    items.push({ id: key, file, ...metadata });
  };

  comments.filter(isFieldReportComment).forEach((comment) => {
    (comment.files ?? []).filter(isFieldEvidenceImage).forEach((file) => {
      add(file, {
        source: 'fieldComment',
        author: comment.user
          ? `${comment.user.firstName} ${comment.user.lastName}`
          : undefined,
        date: comment.updatedAt ?? comment.createdAt
      });
    });
  });

  const directFiles = [
    ...(workOrder?.image ? [workOrder.image] : []),
    ...(workOrder?.files ?? [])
  ];
  directFiles
    .filter((file) => file.type === 'IMAGE')
    .forEach((file) => {
      add(file, { source: 'workOrder', date: file.createdAt });
    });
  return items;
};

export const hasFieldEvidence = (comments: Comment[]): boolean =>
  comments
    .filter(isFieldReportComment)
    .some((comment) => (comment.files ?? []).some(isFieldEvidenceImage));

export const canAddCompletedEvidenceToWorkOrder = (
  status: WorkOrder['status'],
  roleCode?: string
): boolean => status === 'COMPLETE' && roleCode === 'ADMIN';
