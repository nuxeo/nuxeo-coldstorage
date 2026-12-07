/*
* (C) Copyright 2023-2025 Nuxeo (http://nuxeo.com/) and others.
*
* Licensed under the Apache License, Version 2.0 (the "License");
* you may not use this file except in compliance with the License.
* You may obtain a copy of the License at
*
*     http://www.apache.org/licenses/LICENSE-2.0
*
* Unless required by applicable law or agreed to in writing, software
* distributed under the License is distributed on an "AS IS" BASIS,
* WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
* See the License for the specific language governing permissions and
* limitations under the License.
*
* Contributors:
*     Kevin Leturc <kevin.leturc@hyland.com>
*/
library identifier: "platform-ci-shared-library@v0.0.91"

String getWebUIVersion() {
  container('maven') {
    dir('nuxeo-coldstorage-web') {
      return sh(
        returnStdout: true,
        // Web UI pre-release marketplace packages pad the pre-release number (npm alpha.1 -> package alpha.001)
        script: '''
          jq -r '.packages."node_modules/@nuxeo/nuxeo-web-ui-ftest".version' package-lock.json \
          | awk -F'-' '{ if (NF > 1) { split($2, a, "."); printf "%s-%s.%03d\\n", $1, a[1], a[2] } else print $1 }'
        '''
      ).trim()
    }
  }
}

Closure buildUnitTestStage(env) {
  return {
    container('maven') {
      nxWithGitHubStatus(context: "utests/backend/${env}") {
        script {
          def testNamespace = "${CURRENT_NAMESPACE}-coldstorage-${BRANCH_NAME}-${BUILD_NUMBER}-${env}".replaceAll('\\.', '-').toLowerCase()
          nxWithHelmfileDeployment(namespace: testNamespace, environment: "${env}UnitTests", cacheName: env) {
            try {
              def bucketPrefix = "utests-$BRANCH_NAME-$BUILD_NUMBER-${env}/".toLowerCase()
              sh """
                cat ci/mvn/nuxeo-test-${env}.properties \
                  ci/mvn/nuxeo-test-kafka.properties \
                  ci/mvn/nuxeo-test-s3.properties \
                | AWS_BUCKET_PREFIX=${bucketPrefix} envsubst > /root/nuxeo-test-${env}.properties
              """
              retry(3) {
                sh """
                  mvn ${MAVEN_CLI_ARGS} -pl :nuxeo-coldstorage \
                    -Dcustom.environment=${env} \
                    test
                """
              }
            } finally {
              archiveArtifacts artifacts: "**/target-${env}/**/*.log"
              junit allowEmptyResults: true, testResults: "**/target-${env}/surefire-reports/*.xml"
            }
          }
        }
      }
    }
  }
}

pipeline {
  agent {
    label 'jenkins-nuxeo-package-lts-2027'
  }
  options {
    buildDiscarder(logRotator(daysToKeepStr: '60', numToKeepStr: '60', artifactNumToKeepStr: '5'))
    disableConcurrentBuilds(abortPrevious: true)
    githubProjectProperty(projectUrlStr: 'https://github.com/nuxeo/nuxeo-coldstorage')
  }
  environment {
    AWS_ACCESS_KEY_ID = nxK8s.getSecretData(namespace: 'platform', name: 'aws-credentials', key: 'access_key_id')
    AWS_SECRET_ACCESS_KEY = nxK8s.getSecretData(namespace: 'platform', name: 'aws-credentials', key: 'secret_access_key')
    AWS_REGION = 'us-east-1'
    AWS_BUCKET = "nuxeo-platform-coldstorage"
    CURRENT_NAMESPACE = nxK8s.getCurrentNamespace()
    TEST_SERVICE_DOMAIN_SUFFIX = 'svc.cluster.local'
    MAVEN_OPTS = "$MAVEN_OPTS -Xms512m -Xmx3072m"
    MAVEN_CLI_ARGS = "-B -V -nsu -Dnuxeo.skip.enforcer=true -Prelease"
    NUXEO_VERSION = nxMvn.getProperty(key: 'project.parent.version')
    VERSION = nxUtils.getVersion()
    NUXEO_COLDSTORAGE_PACKAGE_PATH = "nuxeo-coldstorage-package/target/nuxeo-coldstorage-package-${VERSION}.zip"
    NUXEO_WEB_UI_VERSION = getWebUIVersion()
  }
  stages {
    stage('Set labels') {
      steps {
        container('maven') {
          script {
            nxK8s.setPodLabels()
          }
        }
      }
    }
    stage('Update version') {
      steps {
        container('maven') {
          script {
            nxMvn.updateVersion()
          }
        }
      }
    }
    stage('Build') {
      parallel {
        stage('Compile') {
          steps {
            container('maven') {
              nxWithGitHubStatus(context: 'compile') {
                echo """
                ----------------------------------------
                Compile
                ----------------------------------------"""
                echo "MAVEN_OPTS=$MAVEN_OPTS"
                sh """
                  mvn ${MAVEN_CLI_ARGS} -T4C install -DskipTests \
                    -Dfrontend-plugin.node.server.id=nexus-internal \
                    -Dfrontend-plugin.node.download.root=https://${NODE_DIST_REGISTRY} \
                    -Dfrontend-plugin.node.npm.userconfig=${NPM_CONFIG_USERCONFIG}
                """
              }
            }
          }
          post {
            always {
              archiveArtifacts artifacts: '**/target/*.jar, **/target/nuxeo-*-package-*.zip'
              junit testResults: '**/target/surefire-reports/*.xml, **/target/failsafe-reports/*.xml', allowEmptyResults: true
            }
          }
        }
        stage('Formatting check') {
          when {
            // if current version is higher than default branch (aka: version in maintenance) run formatting check
            expression { nxGitHub.getReferenceBranch().compareToIgnoreCase(nxGitHub.getDefaultBranch()) > 0 }
          }
          steps {
            container('maven') {
              warnError(message: 'Formatting check has failed') {
                nxWithGitHubStatus(context: 'maven/lint', message: 'Lint') {
                  script {
                    echo """
                    ----------------------------------------
                    Check formatting
                    ----------------------------------------"""
                    sh "git fetch origin lts-2027:origin/lts-2027"
                    sh "mvn ${MAVEN_CLI_ARGS} -V -Dcustom.environment=spotless spotless:check"
                  }
                }
              }
            }
          }
        }
        stage('Enforcer check') {
          steps {
            container('maven') {
              warnError(message: 'Enforcer check has failed') {
                nxWithGitHubStatus(context: 'maven/enforcer', message: 'Enforce') {
                  script {
                    echo """
                    ----------------------------------------
                    Check enforcer rules
                    ----------------------------------------""".stripIndent()
                    sh "mvn ${MAVEN_CLI_ARGS} -Dcustom.environment=enforcer enforcer:enforce"
                  }
                }
              }
            }
          }
        }
      }
    }
    stage('Run unit tests') {
      steps {
        script {
          def stages = [:]
          stages['Frontend'] = {
            container('playwright') {
              nxWithGitHubStatus(context: 'utests/frontend') {
                dir('nuxeo-coldstorage-web') {
                  sh 'npm install'
                  sh 'npm install --no-save playwright'
                  sh 'npx playwright install --with-deps'
                  sh 'npm run test'
                }
              }
            }
          }
          stages['Backend - dev'] = {
            container('maven') {
              nxWithGitHubStatus(context: 'utests/backend/dev') {
                try {
                  // empty file required by the read-project-properties goal of the properties-maven-plugin with the
                  // customEnvironment profile
                  sh 'touch /root/nuxeo-test-dev.properties'
                  retry(3) {
                    sh "mvn ${MAVEN_CLI_ARGS} -pl :nuxeo-coldstorage -Dcustom.environment=dev test"
                  }
                } finally {
                  archiveArtifacts artifacts: '**/target-dev/**/*.log'
                  junit allowEmptyResults: true, testResults: "**/target-dev/surefire-reports/*.xml"
                }
              }
            }
          }
          stages['Backend - MongoDB'] = buildUnitTestStage('mongodb')
          stages['Backend - PostgreSQL'] = buildUnitTestStage('postgresql')
          parallel stages
        }
      }
    }
    stage('Run functional tests') {
      environment {
        AWS_BUCKET_PREFIX = "ftests-$BRANCH_NAME-$BUILD_NUMBER/".toLowerCase()
      }
      steps {
        container('maven') {
          script {
            // target connect preprod if nuxeo-parent is a snapshot version or a build version
            def clidSecret = env.NUXEO_VERSION.matches("^\\d+\\.\\d+(-SNAPSHOT|\\.\\d+)\$") ? 'instance-clid-preprod' : 'instance-clid'
            def clid = nxK8s.getSecretData(namespace: 'platform', name: clidSecret, key: 'instance\\.clid')
            def connectUrl = clidSecret.contains('preprod') ? CONNECT_PREPROD_SITE_URL : CONNECT_PROD_SITE_URL
            def nuxeoWebUIPackage = "nuxeo-web-ui-${NUXEO_WEB_UI_VERSION}"

            nxWithGitHubStatus(context: 'docker/build') {
              sh "mkdir -p ci/docker/target && cp ${NUXEO_COLDSTORAGE_PACKAGE_PATH} ci/docker/target"
              def nuxeoVersion = sh(returnStdout: true,
                script: 'mvn org.apache.maven.plugins:maven-help-plugin:3.3.0:evaluate -Dexpression=nuxeo.platform.version -q -DforceStdout')
              withCredentials([usernamePassword(credentialsId: 'packages.nuxeo.com-auth', usernameVariable: 'YUM_REPO_USERNAME', passwordVariable: 'YUM_REPO_PASSWORD')]) {
                sh 'envsubst < ci/docker/nuxeo-private.repo > ci/docker/nuxeo-private.repo~gen'
              }
              // use withEnv for clid to not print it to the console, which nxDocker does
              withEnv(["CLID=${clid}"]) {
                nxDocker.build(
                  skaffoldFile: 'ci/docker/skaffold.yaml',
                  envVars: [
                    "CONNECT_URL=${connectUrl}",
                    "NUXEO_VERSION=${nuxeoVersion}",
                    "NUXEO_WEB_UI_PACKAGE=${nuxeoWebUIPackage}"
                  ]
                )
              }
            }
            nxWithGitHubStatus(context: 'ftests') {
              def testNamespace = "${CURRENT_NAMESPACE}-coldstorage-${BRANCH_NAME}-${BUILD_NUMBER}-ftests".replaceAll('\\.', '-').toLowerCase()
              nxWithHelmfileDeployment(namespace: testNamespace, environment: "functionalTests", envVars: ["CONNECT_CLID_SECRET=${clidSecret}"],
                secrets: [[name: clidSecret, namespace: 'platform']]) {
                dir('nuxeo-coldstorage-web') {
                  retry(3) {
                    sh """
                      mvn ${MAVEN_CLI_ARGS} com.github.eirslett:frontend-maven-plugin:npm@ftest -Pftest \
                      -Dfrontend-plugin.ftest.nuxeoUrl=http://nuxeo.${NAMESPACE}.svc.cluster.local/nuxeo
                    """
                  }
                }
              }
            }
          }
        }
      }
      post {
        always {
          archiveArtifacts artifacts: 'nuxeo-coldstorage-web/ftest/target/screenshots/**', allowEmptyArchive: true
          cucumber(fileIncludePattern: '**/*.json', jsonReportDirectory: 'nuxeo-coldstorage-web/ftest/target/cucumber-reports/',
            sortingMethod: 'NATURAL')
        }
      }
    }
    stage('Git commit, tag and push') {
      when {
        expression { !nxUtils.isPullRequest() }
      }
      steps {
        container('maven') {
          script {
            echo """
            ----------------------------------------
            Git commit, tag and push
            ----------------------------------------
            """
            nxGit.commitTagPush()
          }
        }
      }
    }
    stage('Deploy Maven artifacts') {
      when {
        expression { !nxUtils.isPullRequest() }
      }
      steps {
        container('maven') {
          nxWithGitHubStatus(context: 'maven/deploy', message: 'Deploy Maven artifacts') {
            script {
              echo """
              ----------------------------------------
              Deploy Maven artifacts
              ----------------------------------------"""
              nxMvn.deploy()
            }
          }
        }
      }
    }
    stage('Deploy Nuxeo package') {
      when {
        expression { !nxUtils.isPullRequest() }
      }
      steps {
        container('maven') {
          nxWithGitHubStatus(context: 'package/deploy', message: 'Deploy Nuxeo packages') {
            script {
              echo """
              ----------------------------------------
              Upload Nuxeo Package to ${CONNECT_PREPROD_SITE_URL}
              ----------------------------------------"""
              nxUtils.postForm(credentialsId: 'connect-preprod', url: "${CONNECT_PREPROD_SITE_URL}marketplace/upload?batch=true",
                  form: ["package=@${NUXEO_COLDSTORAGE_PACKAGE_PATH}"])
            }
          }
        }
      }
    }
    stage('Scan Nuxeo Packages') {
      when {
        expression {
          !nxUtils.isPullRequest()
        }
      }
      steps {
        container('maven') {
          nxWithGitHubStatus(context: 'maven/scan', message: 'Scan Nuxeo packages') {
            script {
              echo """
              ----------------------------------------
              Scan Nuxeo packages
              ----------------------------------------""".stripIndent()
              def parameters = [
                string(name: 'NUXEO_BRANCH', value: BRANCH_NAME),
              ]
              nxUtils.buildWrapped(
                job: 'coldstorage/scan-nuxeo-coldstorage',
                parameters: parameters,
                // Don't wait, as the downstream job doesn't fail if it finds some vulnerabilities, it just creates
                // some Jira issues and notifies in Teams. Thus, the current build cannot be blocked.
                wait: false,
              )
            }
          }
        }
      }
    }
  }
  post {
    always {
      script {
        nxUtils.setBuildDescription()
        nxJira.updateIssues()
        nxUtils.notifyBuildStatusIfNecessary()
      }
    }
  }
}
