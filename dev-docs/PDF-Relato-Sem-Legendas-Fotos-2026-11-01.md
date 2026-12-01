# PDF - relato somente na secao de execucao - 2026-11-01

## Escopo

Remover a repeticao do relato do tecnico sob cada foto. O texto permanece na
secao Relato de execucao. Aplica-se ao PDF individual e ao bulk pelo fragmento
compartilhado work-order-report-body.html. O CSS exclusivo da legenda foi
removido. Nao altera fotos, vinculos, autores, datas, assinatura, filtros,
permissoes, questionario ou dados persistidos.

Origem do problema observado pelo usuario em producao: quando uma foto pertence
a um relato, WorkOrderReportService fornece esse texto em evidence.note. O
template tambem o imprimia em cada celula da galeria. A manutencao dos vinculos
da WO000090 revelou o comportamento; nao e perda de fotos nem duplicacao do
registro do relato.

## Testes

- Regressao nova WorkOrderReportEvidenceLayoutTest usa EmailConfiguration real,
  mocks de dados/storage, duas OS sinteticas com quatro fotos cada, primeira
  com assinatura sintetica e segunda sem assinatura. Individual: uma OS;
  bulk: duas OS, mesmo cliente sintetico.
- Red: teste falhou antes da alteracao, esperava uma ocorrencia do relato e
  encontrou cinco no individual (uma no relato e quatro nas fotos).
- Green inicial: 30 testes passaram. Regressao final: 72 testes, zero falhas,
  erros ou skips; Maven package offline aprovado em container descartavel,
  1m11s. Inclui escopo bulk, autorizacao, cache controller/snapshot/migration,
  tecnicos, status e paridade de corpo. Nao e um novo teste de concorrencia
  real do cache PostgreSQL; essa suite dedicada nao foi executada.
- Ajustada a expectativa legada de paridade: nota exclusiva de foto nao deve
  aparecer no PDF; relato, respostas, tecnicos e assinatura continuam presentes.
- Dois PDFs de QA gerados pelo renderer real. pypdf confirma uma ocorrencia do
  relato por OS e preservacao de quatro/oito imagens mais assinatura sintetica.
  Poppler renderizou todas as quatro paginas (individual uma; bulk tres),
  inspecionadas visualmente sem legendas repetidas ou perda de fotos.
- Limitacao ja conhecida mantida: aceite/assinatura pode ir para pagina propria
  no bulk. Esta entrega nao e uma reformulacao de paginacao.
- git diff --check aprovado. Excluido somente o teste nao rastreado preexistente
  WorkOrderCustomerScopeWriteAuthorizationTest da copia de testes no container;
  original local preservado. Sem alteracao de dependencias/lockfiles.

## Publicacao

Ainda sem commit, push ou deploy. Para aplicar em producao e necessario publicar
a API que contem os templates. Nao requer frontend, APK ou migracao de banco.
Depois da publicacao, solicitar novamente o PDF individual e gerar novo bulk.
O cache individual inclui o hash dos recursos do template; a nova versao
invalida naturalmente o PDF antigo. PDFs baixados e bulks ja gerados nao mudam.

As mudancas locais anteriores da galeria web continuam separadas e nao foram
revertidas nem incorporadas a esta correcao do PDF. Nao houve escrita ou acesso
ao servidor de producao por ferramentas do agente nesta etapa.

Logs/artefatos locais (nao incluir no Git):
- tmp/pdf-captions-red-20261101.log
- tmp/pdf-captions-green-20261101.log
- tmp/pdf-captions-regression-20261101.log
- output/pdf/qa-sem-legendas-20261101/validation.json
- output/pdf/qa-sem-legendas-20261101/ (PDFs e PNGs sinteticos)

Graphify: atualizacao CLI anterior encerrada apos varredura longa sem resultado;
atualizacao incremental AST dos oito arquivos alterados iniciada, sem clustering
ou LLM, com log tmp/graphify-evidence-captions-incremental-20261101.log. Conferir
termino antes de alegar que o grafo foi atualizado completamente.
