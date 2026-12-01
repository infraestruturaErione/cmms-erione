# Web - evidencias de imagens anexadas a OS - 2026-11-01

## Contexto

Usuario anexou quatro imagens a WO000090 em producao. Consulta fornecida pelo
usuario identifica OS 1357, empresa 2, arquivos 1037 a 1040 originalmente tipo
OTHER (ordinal 1). Apos orientacao de correcao controlada para IMAGE (ordinal 0),
o usuario apresentou PDF com cinco registros, dois visualmente semelhantes, e
galeria web vazia. Nao houve acesso nem execucao de comandos em producao pelo
agente nesta etapa; o screenshot nao comprova identidade binaria das imagens.

## Causa e correcao

- FieldEvidenceGallery consultava somente anexos de comentarios com prefixo
  [Relato em campo]. O PDF consulta tambem a imagem principal e arquivos da OS.
- getFieldEvidenceItems centraliza a lista visual e seu contador. Preserva a
  ordem/autoria/data dos relatos, depois inclui imagem principal e anexos IMAGE.
- Anexos diretos usam a identificacao Anexos da OS e a data real de criacao do
  arquivo, quando disponivel. Nao atribuem uma foto administrativa ao executor.
- O mesmo ID e exibido uma vez, mesmo presente em varios vinculos. Uploads com
  IDs diferentes nao sao descartados por nome ou semelhanca visual. Nao ha hash
  de conteudo, download adicional, exclusao ou alteracao no MinIO.
- Preserva seis fotos por lote, carregamento lazy/async, placeholders de falha,
  viewer completo, assinatura, bloqueio de OS concluida e formulario de relatos.
- Tipo IMAGE explicito e reconhecido mesmo em URLs sem extensao. A deteccao
  legada por extensao dos relatos foi mantida; anexos diretos exigem IMAGE,
  conforme a classificacao que permite incorpora-los ao PDF.

## Limites

Somente frontend web e testes foram alterados. Sem backend, SQL de escrita,
mobile, PDF/template, deploy, commit ou push nesta etapa. O upload generico
Adicionar arquivo continua classificando seus envios como OTHER; esta entrega
nao o converte automaticamente em upload fotografico. A correcao dos quatro
registros fornecida ao usuario e uma manutencao separada do banco de producao.

A repeticao no PDF continua pendente de diagnostico dos vinculos em producao:
imagem principal, arquivos da OS e fotos dos relatos. O PDF ja deduplica por ID;
arquivos iguais enviados com IDs diferentes permanecem separados. Nao remover
assinatura, relatos ou objetos para tentar esconder a repeticao.

## Verificacao

Suite completa passou: 26 suites e 236 testes, incluindo quatro novas regressoes
(quatro anexos diretos em OS concluida, deduplicacao entre fontes, paginacao/
imagem sem URL/extensao/comentario interno, uploads distintos com nome igual).
Build padrao npm run build concluiu com Compiled successfully e exit code 0.
git diff --check passou. Sem validacao visual autenticada da producao nesta etapa.

A verificacao standalone com TypeScript 4.7 local falhou no parser de tipos do
i18next instalado. Verificacao adicional com TypeScript 5.8 ja instalado no
mobile encontrou erros em outros modulos (por exemplo Workflows e Vendors),
mas nenhum nos tres arquivos TypeScript alterados; nao e uma checagem global
verde. Nenhuma dependencia, lockfile ou tsconfig foi alterado para contornar isso.
O primeiro comando de teste encontrou EPERM no cache temporario do ambiente;
reexecucao com cache local no workspace funcionou. Nao alegar red test funcional
anterior a correcao, pois aquela primeira execucao nao chegou a executar testes.
Atualizacao AST do Graphify iniciada com --no-cluster; verificar seu log antes
de afirmar que terminou. Nao usar extracao semantica ou custos de API.

Logs locais (nao destinados ao Git):
- tmp/web-evidence-tests-final-20261101.log
- tmp/web-evidence-build-20261101.log
- tmp/web-evidence-types-20261101.log
- tmp/graphify-evidence-gallery-20261101.log
