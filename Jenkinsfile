// SmartCampus-Demo : agent Windows local avec Docker Desktop et Java 21.
// Le namespace smartcampus-demo et ses trois deployments existent deja.
pipeline {
    agent { label 'built-in' }
    options {
        skipDefaultCheckout(true)
        disableConcurrentBuilds()
        skipStagesAfterUnstable()
        timeout(time: 60, unit: 'MINUTES')
    }
    // Jenkins local : verifier GitHub toutes les deux minutes.
    triggers { pollSCM('H/2 * * * *') }
    environment {
        KUBE = 'kubectl --context docker-desktop -n smartcampus-demo'
        NEXT_TELEMETRY_DISABLED = '1'
    }
    stages {
        stage('1. Git') {
            steps {
                script {
                    def gitInfo = checkout scm
                    env.SOURCE_BRANCH = gitInfo.GIT_BRANCH
                    env.REVISION = gitInfo.GIT_COMMIT
                    env.IMAGE_TAG = "ci-${env.BUILD_NUMBER}-${env.REVISION}"
                }
                // Ce job classique lit uniquement */main. Ne pas ignorer silencieusement les etapes protegees.
                script {
                    if (env.JOB_BASE_NAME == 'SmartCampus-Demo' && env.SOURCE_BRANCH != 'origin/main') {
                        error('SmartCampus-Demo attend origin/main. Verifier la configuration SCM.')
                    }
                }
                echo "Branche : ${env.SOURCE_BRANCH} | Commit : ${env.REVISION}"
                // Verifier Docker avant les tests d'integration Maven.
                bat 'docker info >nul'
                // Valeur fictive limitee a la validation. Aucun conteneur ne demarre.
                withEnv(['POSTGRES_PASSWORD=compose-validation-only']) {
                    bat 'docker compose -f compose.yaml config --quiet'
                }
            }
        }
        stage('2. Backend - Maven et PostgreSQL') {
            steps {
                dir('backend/demo') {
                    bat 'mvnw.cmd -B clean verify -Ppostgres-it org.apache.maven.plugins:maven-dependency-plugin:3.8.1:copy-dependencies'
                }
            }
            post {
                always {
                    junit testResults: 'backend/demo/target/*-reports/TEST-*.xml'
                }
            }
        }
        stage('3. Frontend - Next.js') {
            steps {
                dir('frontend') {
                    // Ne jamais republier le rapport d'un ancien build.
                    bat 'if exist "test-results\\vitest.xml" del /q "test-results\\vitest.xml"'
                    bat 'npm.cmd ci'
                    bat 'npm.cmd run typecheck'
                    bat 'npm.cmd run lint'
                    bat 'npm.cmd test -- --maxWorkers=2 --reporter=default --reporter=junit --outputFile.junit=test-results/vitest.xml'
                    bat 'npm.cmd run build'
                }
            }
            post {
                always {
                    // Un echec avant Vitest (installation, types, lint) ne produit pas de XML.
                    junit testResults: 'frontend/test-results/vitest.xml', allowEmptyResults: true
                }
            }
        }
        stage('4. SonarQube') {
            when { environment name: 'SOURCE_BRANCH', value: 'origin/main' }
            steps {
                withCredentials([string(credentialsId: 'smartcampus-sonar-token', variable: 'SONAR_TOKEN')]) {
                    bat 'docker run --rm --network smartcampus-sonar -e SONAR_HOST_URL=http://sonarqube:9000 -e SONAR_TOKEN -v "%CD%:/usr/src" sonarsource/sonar-scanner-cli:12.5.0.4351_8.5.0'
                }
            }
        }
        stage('5. Terraform - validation') {
            steps {
                // Une seconde tentative en cas de panne du registre HashiCorp.
                retry(2) {
                    bat 'powershell.exe -NoProfile -NonInteractive -ExecutionPolicy Bypass -File backend/scripts/ci-terraform-validate.ps1'
                }
            }
        }
        stage('6. Docker - deux images locales') {
            steps {
                // Le contexte Git exclut node_modules, .next et les fichiers locaux.
                bat 'git archive --format=tar --output=ci-sources.tar %REVISION% -- backend frontend .dockerignore'
                bat 'docker build -f backend/Dockerfile --build-arg VCS_REF=%REVISION% --build-arg IMAGE_VERSION=%IMAGE_TAG% -t smartcampus-backend:%IMAGE_TAG% - < ci-sources.tar'
                bat 'docker build -f frontend/Dockerfile --build-arg SMARTCAMPUS_API_INTERNAL_URL=http://smartcampus:80 -t smartcampus-frontend:%IMAGE_TAG% - < ci-sources.tar'
            }
        }
        stage('7. Trivy - deux images') {
            steps {
                bat 'powershell.exe -NoProfile -NonInteractive -ExecutionPolicy Bypass -File ci/demo/scan-images.ps1'
            }
        }
        stage('8. Docker Hub - publication et verification') {
            when { environment name: 'SOURCE_BRANCH', value: 'origin/main' }
            steps {
                withCredentials([usernamePassword(credentialsId: 'smartcampus-dockerhub', usernameVariable: 'HUB_USER', passwordVariable: 'HUB_PAT')]) {
                    bat 'powershell.exe -NoProfile -NonInteractive -ExecutionPolicy Bypass -File ci/demo/publish-private.ps1'
                }
            }
        }
        stage('9. Terraform - plan, apply et controle PVC') {
            when { environment name: 'SOURCE_BRANCH', value: 'origin/main' }
            steps {
                bat 'powershell.exe -NoProfile -NonInteractive -ExecutionPolicy Bypass -File ci/demo/apply-test.ps1'
            }
        }
        stage('10. Kubernetes - mise a jour de la demo') {
            when { environment name: 'SOURCE_BRANCH', value: 'origin/main' }
            steps {
                // Verifier les deux cibles avant de modifier la premiere.
                bat '%KUBE% get deployment smartcampus smartcampus-frontend'
                bat '%KUBE% set image deployment/smartcampus smartcampus=smartcampus-backend:%IMAGE_TAG%'
                bat '%KUBE% rollout status deployment/smartcampus --timeout=240s'
                bat '%KUBE% set image deployment/smartcampus-frontend smartcampus-frontend=smartcampus-frontend:%IMAGE_TAG%'
                bat '%KUBE% rollout status deployment/smartcampus-frontend --timeout=240s'
            }
        }
        stage('11. Verification du site et de son API') {
            when { environment name: 'SOURCE_BRANCH', value: 'origin/main' }
            steps {
                bat '%KUBE% get pods'
                // Depuis le frontend, verifier le Service backend et sa connexion PostgreSQL.
                bat '''%KUBE% exec deployment/smartcampus-frontend -- node -e "fetch('http://smartcampus/actuator/health/readiness',{redirect:'manual',signal:AbortSignal.timeout(10000)}).then(async r=>{console.log('Readiness HTTP',r.status);if(r.status!==200||(await r.json()).status!=='UP')process.exit(1)}).catch(e=>{console.error(e.message);process.exit(1)})"'''
                // Depuis Next.js, /login doit repondre 200 et /api/auth/me sans session 401.
                bat '''%KUBE% exec deployment/smartcampus-frontend -- node -e "fetch('http://127.0.0.1:3000/login',{redirect:'manual'}).then(r=>{console.log('Login HTTP',r.status);if(r.status!==200)process.exit(1)})"'''
                bat '''%KUBE% exec deployment/smartcampus-frontend -- node -e "fetch('http://127.0.0.1:3000/api/auth/me',{redirect:'manual'}).then(r=>{console.log('API HTTP',r.status);if(r.status!==401)process.exit(1)})"'''
            }
        }
    }
}
