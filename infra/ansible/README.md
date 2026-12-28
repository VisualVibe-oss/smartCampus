# Bootstrap local Ansible — SmartCampus (Jenkins + agent dédié)

Ce playbook prépare **une nouvelle machine Linux locale** avant toute exécution de Jenkins : il est **indépendant de Jenkins** (aucun job ne l'invoque, aucun outil n'est réinstallé à chaque build CI). Le contrôleur Jenkins et l'agent tournent sur la même machine mais avec **deux comptes de service et deux processus distincts**. Il ne configure pas les agents Windows et Arch décrits dans `docs/ci/README.md`; ces systèmes nécessitent une préparation locale distincte, puis doivent vérifier les prérequis sous le compte de l’agent.

Cible unique : `docker-desktop` / namespace `smartcampus-test`, **aucun cloud ni production**. Les archives vérifiées sont actuellement publiées avec des sommes x86_64; les architectures ARM ne sont pas dans la matrice prise en charge.

## 1. Systèmes pris en charge

| Famille | Versions (x86_64 uniquement) |
| --- | --- |
| Debian | 12, 13 |
| Ubuntu | 22.04, 24.04, 26.04 |
| RHEL / Rocky / AlmaLinux / CentOS | 9, 10 |
| Fedora | >= 40 |

Prérequis : `systemd`, `apt` ou `dnf`, accès `sudo`, **Docker Desktop pour Linux avec Kubernetes activé** (fournit le daemon accessible et le contexte `docker-desktop`). Toute autre distribution (Arch, Linux Mint, SUSE, WSL sans systemd, …) est refusée par le rôle `preflight` avec un message explicite, sans aucune tentative d'installation.

Le daemon `dockerd` natif (`docker-ce`) et le cluster Kubernetes de Docker Desktop **ne sont pas interchangeables** : par défaut (`smartcampus_install_docker_engine: false`), seul le CLI Docker + le plugin Compose sont installés depuis le dépôt officiel Docker ; le daemon est celui de Docker Desktop. Le playbook ne modifie jamais le contexte global de `kubectl` : toutes les vérifications utilisent `kubectl --context docker-desktop` en lecture seule.

## 2. Installer Ansible sur la machine de bootstrap

Ansible core >= 2.16 (testé avec 2.22) via le dépôt de la distribution, par exemple :

```bash
# Debian/Ubuntu
sudo apt-get update && sudo apt-get install -y ansible python3

# RHEL/Fedora
sudo dnf install -y ansible-core python3
```

Aucune collection tierce n'est requise : tous les modules sont `ansible.builtin.*`.

## 3. Contenu

```text
infra/ansible/
├── ansible.cfg                     # inventaire par defaut, become desactive par defaut
├── inventory/hosts.ini             # inventaire localhost (sans secret)
├── inventory/hosts.ini.example     # modele commente
├── group_vars/all/main.yml         # versions epinglees, pins, chemins (SANS SECRET)
├── group_vars/all/vault.yml.example# modele Vault (SANS SECRET)
├── site.yml                        # point d'entree + handlers (systemd, redemarrages)
└── roles/
    ├── preflight/                  # OS/version/systemd + limites --check
    ├── system/                     # paquets de base (ca-certificates, git, jq, acl, ...)
    ├── java/                       # JDK 21 (controleur Jenkins + builds du projet)
    ├── tools/                      # Node.js 24, PowerShell 7, Terraform 1.17.3, kubectl 1.36.1
    ├── docker/                     # CLI + Compose (depot officiel), verifications daemon/contexte
    ├── jenkins/                    # depot officiel signed-by + cle GPG verifiee, 0 exécuteur
    ├── agent/                      # agent smartcampus-agent privilegie pour main/CD
```

Rôles/tags disponibles : `system`, `tools`, `docker`, `jenkins`, `agent`, `always` (preflight). Les handlers rechargent systemd et redémarrent uniquement les services dont la configuration a changé. Le dépôt Jenkins est la ligne stable officielle `pkg.jenkins.io`; son artefact clé `jenkins.io-2026.key` est contrôlé par le fingerprint complet `5E386EADB55F01504CAE8BCF7198F4B714ABFC68` avant activation du dépôt.

Versions épinglées dans `group_vars/all/main.yml` : JDK 21, Node.js `24.24.0`, PowerShell `7.4.6`, Terraform `1.17.3`, kubectl `1.36.1` ; les archives tierces sont contrôlées par `checksum: sha256:...`. Les téléchargements binaires sont actuellement épinglés en x86_64 ; arm64 n'est pas encore pris en charge par ce bootstrap.

## 4. Commandes de bootstrap

Depuis `infra/ansible/` :

```bash
# 1. Validation de syntaxe (aucune modification)
ansible-playbook --syntax-check -i inventory/hosts.ini site.yml

# 2. Simulation (aucune installation, aucune elevation, arrete des preflight si OS non supporte)
ansible-playbook --check -i inventory/hosts.ini site.yml

# 3. Execution reelle sur une distribution supportee (elevation explicite)
ansible-playbook -i inventory/hosts.ini site.yml --become --ask-become-pass \
  --ask-vault-pass        # uniquement si group_vars/all/vault.yml est present

# Execution ciblee par tags, par exemple apres activation de Docker Desktop :
ansible-playbook -i inventory/hosts.ini site.yml --tags docker,agent --become --ask-become-pass
```

### Limites du mode `--check`

`--check` valide la syntaxe, la matrice OS/version et l'état des fichiers, **sans installer ni modifier le système**. Il ne permet pas de vérifier : la validité du secret JNLP, la connexion réelle de l'agent au contrôleur, l'accès effectif au daemon Docker, le contexte `kubectl docker-desktop` ni le téléchargement de `agent.jar`. Sur une machine non prise en charge (ex. Arch Linux), `--check` s'arrête volontairement au rôle `preflight`.

## 5. Secret JNLP : procédure manuelle ou Ansible Vault

Le secret de l'agent **n'est jamais stocké dans Git ni affiché dans les logs** (toutes les tâches qui le manipulent utilisent `no_log: true`).

**Option A — procédure manuelle (recommandée pour le premier essai)** : lancer le playbook sans secret. L’unité systemd `smartcampus-agent` est installée mais non démarrée. Ensuite :

1. Ouvrir `http://127.0.0.1:8090` et créer le premier compte administrateur (l'assistant initial est désactivé par le playbook).
2. Créer le nœud `smartcampus-local-agent` : **label `smartcampus-local`**, `2` exécuteurs, répertoire de travail `/opt/smartcampus-agent/work`, lancement « via agent.jar » sans exécuter la commande affichée.
3. Copier le secret JNLP du nœud depuis Jenkins dans son fichier système hors Git :
   ```bash
   sudo install -d -m 0750 -o root -g smartcampus-agent /etc/smartcampus-agent
   read -r -s -p 'Main agent secret: ' SMARTCAMPUS_AGENT_SECRET; echo
   printf '%s' "$SMARTCAMPUS_AGENT_SECRET" | sudo install -m 0640 -o root -g smartcampus-agent /dev/stdin /etc/smartcampus-agent/jenkins-agent-secret
   unset SMARTCAMPUS_AGENT_SECRET
   sudo systemctl daemon-reload
   sudo systemctl enable --now smartcampus-agent
   sudo systemctl status smartcampus-agent --no-pager
   ```
   Ne jamais coller ce secret dans un fichier versionné ni dans un journal CI.

**Option B — Ansible Vault** (fichier chiffré ignoré par Git) :

```bash
ansible-vault create group_vars/all/vault.yml
# y ecrire sans valeur en clair dans le shell :
# vault_jenkins_agent_secret: "..."
ansible-playbook -i inventory/hosts.ini site.yml --become --ask-become-pass --ask-vault-pass
```

**Option C — variable d'environnement éphémère** :

```bash
read -r -s -p 'Main agent secret: ' SMARTCAMPUS_JENKINS_AGENT_SECRET; echo
export SMARTCAMPUS_JENKINS_AGENT_SECRET
ansible-playbook -i inventory/hosts.ini site.yml --become --ask-become-pass
unset SMARTCAMPUS_JENKINS_AGENT_SECRET
```

## 6. Résultat attendu et vérifications en lecture seule

| Élément | Valeur |
| --- | --- |
| Contrôleur Jenkins | `http://127.0.0.1:8090`, service `jenkins`, **0 exécuteur**, label `smartcampus-controller` |
| Agent main/CD privilégié | service `smartcampus-agent`, compte `smartcampus-agent`, label **`smartcampus-local`** |
| Répertoire de travail agent | `/opt/smartcampus-agent/work` |
| État Terraform privé | `/opt/smartcampus-agent/.smartcampus-state/terraform/smartcampus-k8s` (mode `0700`, hors Git et hors workspace Jenkins) |
| Kubeconfig agent | `/opt/smartcampus-agent/.kube/config` (copie `0600` du kubeconfig Docker Desktop, contenu jamais lu/affiché par Ansible) |

Vérifications sans écriture Kubernetes :

```bash
java -version                                            # JDK 21 par defaut
node --version && npm --version && pwsh --version
terraform version && kubectl version --client
docker version --format '{{.Server.Version}}' && docker compose version
kubectl config get-contexts -o name
kubectl --context docker-desktop get namespace smartcampus-test
```

## 7. Sécurité et interdictions

- Le compte `smartcampus-agent` appartient au groupe `docker` et dispose d'une copie du kubeconfig `docker-desktop` : **ces droits sont équivalents à un accès root sur la machine**. En conséquence, **aucun build de PR ni de fork non fiable ne doit être exécuté sur le label `smartcampus-local`** ; seuls les commits de confiance de `main` du dépôt autorisé peuvent y accéder. Les Jenkinsfiles verrouillent l'exécution sur ce label (jamais `built-in`).
- Le playbook ne fait **jamais** : `terraform apply`, `terraform destroy`, `kubectl apply`, installation ou mise à jour d'outils pendant un build CI, lecture/affichage de secrets, tokens, kubeconfig ou mots de passe.
- Aucun secret n'est versionné : `group_vars/all/vault.yml`, `*.vault`, `*.tfstate`, `kubeconfig*` sont ignorés par `.gitignore`.
- Pour un nettoyage **non destructif** : `sudo systemctl disable --now smartcampus-agent` et `sudo systemctl disable --now jenkins` ; ne pas supprimer `/opt/smartcampus-agent/work`, `~/.smartcampus-state` ni le PVC `postgres-data`.

## 8. Diagnostics

- « DISTRIBUTION NON PRISE EN CHARGE » : se référer à la matrice §1 ; aucune installation n'a été tentée.
- « ELEVATION REQUISE » : relancer avec `--become --ask-become-pass`.
- « Le contexte 'docker-desktop' … n'est pas accessible » : démarrer Docker Desktop, activer Kubernetes, attendre `kubectl --context docker-desktop get nodes`, puis relancer `--tags docker,agent`. L'absence du namespace `smartcampus-test` avant la CD est normale; Terraform le créera après approbation. Le playbook ne bascule pas le contexte courant.
- Agent « offline » dans Jenkins : vérifier `-secret @/etc/smartcampus-agent/jenkins-agent-secret`, le label `smartcampus-local`, l'URL `http://127.0.0.1:8090` et `journalctl -u smartcampus-agent -n 50 --no-pager` (le journal du service ne contient pas le secret).
