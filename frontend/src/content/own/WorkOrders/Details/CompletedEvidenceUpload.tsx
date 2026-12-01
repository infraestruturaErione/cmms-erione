import AddPhotoAlternateTwoToneIcon from '@mui/icons-material/AddPhotoAlternateTwoTone';
import DeleteTwoToneIcon from '@mui/icons-material/DeleteTwoTone';
import {
  Box,
  Button,
  CircularProgress,
  Dialog,
  DialogActions,
  DialogContent,
  DialogTitle,
  Grid,
  IconButton,
  Stack,
  Typography
} from '@mui/material';
import { ChangeEvent, useContext, useEffect, useMemo, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { CustomSnackBarContext } from '../../../../contexts/CustomSnackBarContext';
import { addCompletedWorkOrderEvidence } from '../../../../slices/comment';
import { useDispatch } from '../../../../store';
import { getErrorMessage } from '../../../../utils/api';

interface CompletedEvidenceUploadProps {
  workOrderId: number;
}

const MAX_EVIDENCE_FILES = 10;

export default function CompletedEvidenceUpload({
  workOrderId
}: CompletedEvidenceUploadProps) {
  const dispatch = useDispatch();
  const { t }: { t: any } = useTranslation();
  const { showSnackBar } = useContext(CustomSnackBarContext);
  const [open, setOpen] = useState(false);
  const [submitting, setSubmitting] = useState(false);
  const [files, setFiles] = useState<globalThis.File[]>([]);
  const previews = useMemo(
    () => files.map((file) => ({ file, url: URL.createObjectURL(file) })),
    [files]
  );

  useEffect(
    () => () => previews.forEach(({ url }) => URL.revokeObjectURL(url)),
    [previews]
  );

  const close = () => {
    if (submitting) return;
    setOpen(false);
    setFiles([]);
  };

  const selectFiles = (event: ChangeEvent<HTMLInputElement>) => {
    const selected = Array.from(event.target.files ?? []).filter((file) =>
      file.type.startsWith('image/')
    );
    setFiles((current) => {
      const additions = selected.filter(
        (candidate) =>
          !current.some(
            (file) =>
              file.name === candidate.name &&
              file.size === candidate.size &&
              file.lastModified === candidate.lastModified
          )
      );
      return [...current, ...additions].slice(0, MAX_EVIDENCE_FILES);
    });
    event.target.value = '';
  };

  const submit = async () => {
    if (!files.length || submitting) return;
    setSubmitting(true);
    try {
      await dispatch(addCompletedWorkOrderEvidence(workOrderId, files));
      showSnackBar(t('completed_evidence_saved'), 'success');
      setFiles([]);
      setOpen(false);
    } catch (error) {
      showSnackBar(getErrorMessage(error), 'error');
    } finally {
      setSubmitting(false);
    }
  };

  return (
    <>
      <Button
        variant="outlined"
        size="small"
        startIcon={<AddPhotoAlternateTwoToneIcon />}
        onClick={() => setOpen(true)}
      >
        {t('attach_photos')}
      </Button>
      <Dialog fullWidth maxWidth="sm" open={open} onClose={close}>
        <DialogTitle>{t('attach_photos_to_completed_work_order')}</DialogTitle>
        <DialogContent dividers>
          <Typography variant="body2" color="text.secondary" sx={{ mb: 2 }}>
            {t('completed_evidence_helper')}
          </Typography>

          {previews.length > 0 && (
            <Grid container spacing={1} sx={{ mb: 2 }}>
              {previews.map(({ file, url }, index) => (
                <Grid item xs={4} sm={3} key={`${file.name}-${file.lastModified}`}>
                  <Box
                    sx={{
                      position: 'relative',
                      paddingTop: '76%',
                      borderRadius: 1,
                      overflow: 'hidden',
                      bgcolor: 'action.hover'
                    }}
                  >
                    <Box
                      component="img"
                      src={url}
                      alt={file.name}
                      sx={{
                        position: 'absolute',
                        inset: 0,
                        width: '100%',
                        height: '100%',
                        objectFit: 'cover'
                      }}
                    />
                    <IconButton
                      size="small"
                      aria-label={t('remove_photo')}
                      disabled={submitting}
                      onClick={() =>
                        setFiles((current) =>
                          current.filter((_, fileIndex) => fileIndex !== index)
                        )
                      }
                      sx={{
                        position: 'absolute',
                        top: 4,
                        right: 4,
                        color: '#fff',
                        bgcolor: 'rgba(8,18,38,0.68)',
                        '&:hover': { bgcolor: 'rgba(8,18,38,0.88)' }
                      }}
                    >
                      <DeleteTwoToneIcon fontSize="small" />
                    </IconButton>
                  </Box>
                </Grid>
              ))}
            </Grid>
          )}

          <Stack direction="row" alignItems="center" spacing={1.5}>
            <Button
              component="label"
              variant={files.length ? 'text' : 'outlined'}
              startIcon={<AddPhotoAlternateTwoToneIcon />}
              disabled={submitting || files.length >= MAX_EVIDENCE_FILES}
            >
              {t(files.length ? 'add_more_photos' : 'select_photos')}
              <input
                hidden
                type="file"
                accept="image/*"
                multiple
                onChange={selectFiles}
              />
            </Button>
            <Typography variant="caption" color="text.secondary">
              {t('selected_photos_count', {
                count: files.length,
                max: MAX_EVIDENCE_FILES
              })}
            </Typography>
          </Stack>
        </DialogContent>
        <DialogActions sx={{ px: 3, py: 2 }}>
          <Button onClick={close} disabled={submitting}>
            {t('cancel')}
          </Button>
          <Button
            variant="contained"
            onClick={submit}
            disabled={!files.length || submitting}
            startIcon={submitting ? <CircularProgress size="1rem" /> : undefined}
          >
            {t('attach_photos')}
          </Button>
        </DialogActions>
      </Dialog>
    </>
  );
}
